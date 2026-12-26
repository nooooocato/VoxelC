package dev.voxelc.adapter.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.backend.vulkan.RenderpearlVulkanBackendPort;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.testutil.HardwareProbeFixtures;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RenderpearlVulkanBackendPortTest {

    @Test
    void probesActiveVulkanHardwareAndSolvesAdaptiveParameters() {
        VulkanPhysicalDeviceInfo rtx4090 = HardwareProbeFixtures.rtx4090();
        RenderpearlVulkanBackendPort port =
                new RenderpearlVulkanBackendPort(
                        new StubProbeSource(
                                true,
                                101L,
                                202L,
                                303L,
                                Set.of(
                                        "shaderInt64",
                                        "shaderBufferInt64Atomics",
                                        "shaderSharedInt64Atomics",
                                        "descriptorIndexing",
                                        "VK_EXT_subgroup_size_control"),
                                Optional.of(rtx4090),
                                null));

        assertTrue(port.isVulkanBackendActive());
        assertEquals(101L, port.physicalDeviceHandle());
        assertEquals(202L, port.deviceHandle());
        assertEquals(303L, port.currentCommandBufferHandle());
        assertTrue(port.isBufferInt64AtomicsEnabled());
        assertTrue(port.isSharedInt64AtomicsEnabled());
        assertTrue(port.isBindlessTexturesEnabled());
        assertTrue(port.isSubgroupSizeControlEnabled());

        RenderpearlVulkanBackendPort.ProbeResult result = port.probeIfNeeded(true);
        assertEquals(CapabilityEvaluator.BackendStatus.ACTIVE, result.decision().status());
        assertTrue(result.decision().isActive());
        assertTrue(result.solvedParameters().isPresent());
        assertEquals(rtx4090.deviceName(), result.hardwareSnapshot().gpuName());
        assertEquals(result, port.probeIfNeeded(true));
    }

    @Test
    void reportsMissingInt64AtomicsAndUnsupportedBackendClearly() {
        RenderpearlVulkanBackendPort missingAtomics =
                new RenderpearlVulkanBackendPort(
                        new StubProbeSource(
                                true,
                                10L,
                                20L,
                                0L,
                                Set.of("shaderInt64"),
                                Optional.of(HardwareProbeFixtures.pascal1070()),
                                null));
        RenderpearlVulkanBackendPort.ProbeResult missingResult = missingAtomics.probeIfNeeded(true);
        assertEquals(
                CapabilityEvaluator.BackendStatus.MISSING_INT64_ATOMICS,
                missingResult.decision().status());
        assertFalse(missingResult.decision().isActive());
        assertTrue(missingResult.decision().reason().contains("shaderBufferInt64Atomics"));

        RenderpearlVulkanBackendPort nonVulkan =
                new RenderpearlVulkanBackendPort(
                        new StubProbeSource(false, 0L, 0L, 0L, Set.of(), Optional.empty(), null));
        RenderpearlVulkanBackendPort.ProbeResult nonVkResult = nonVulkan.probeIfNeeded(true);
        assertEquals(
                CapabilityEvaluator.BackendStatus.UNSUPPORTED_BACKEND,
                nonVkResult.decision().status());
        assertFalse(nonVkResult.decision().isActive());
    }

    @Test
    void catchesProbeExceptionsAndReturnsInitFailedWithReason() {
        RenderpearlVulkanBackendPort broken =
                new RenderpearlVulkanBackendPort(
                        new StubProbeSource(
                                true,
                                1L,
                                2L,
                                0L,
                                Set.of("shaderInt64", "shaderBufferInt64Atomics"),
                                Optional.empty(),
                                new IllegalStateException("vkGetPhysicalDeviceProperties failed")));

        RenderpearlVulkanBackendPort.ProbeResult result = broken.probeIfNeeded(true);
        assertEquals(CapabilityEvaluator.BackendStatus.INIT_FAILED, result.decision().status());
        assertFalse(result.decision().isActive());
        assertEquals("vkGetPhysicalDeviceProperties failed", result.decision().reason());
    }

    @Test
    void forwardsArchitectureTierSoDiscretePascalWithMinmaxSelectsImrSsboMinmax() {
        VulkanPhysicalDeviceInfo pascalWithMinmax =
                VulkanPhysicalDeviceInfo.builder()
                        .deviceName("NVIDIA GeForce GTX 1070")
                        .vendorId(0x10DE)
                        .deviceId(0x1B81)
                        .deviceType(2)
                        .apiVersion((1 << 22) | (2 << 12))
                        .maxComputeSharedMemorySize(49_152)
                        .subgroupSize(32)
                        .minSubgroupSize(32)
                        .maxSubgroupSize(32)
                        .dedicatedVramBytes(8L << 30)
                        .shaderInt64(true)
                        .shaderBufferInt64Atomics(true)
                        .shaderSharedInt64Atomics(true)
                        .bindlessTextures(true)
                        .subgroupSizeControl(true)
                        .samplerFilterMinmax(true)
                        .shaderFloat16(false)
                        .build();

        RenderpearlVulkanBackendPort port =
                new RenderpearlVulkanBackendPort(
                        new StubProbeSource(
                                true,
                                1L,
                                2L,
                                3L,
                                Set.of(
                                        "shaderInt64",
                                        "shaderBufferInt64Atomics",
                                        "shaderSharedInt64Atomics",
                                        "descriptorIndexing",
                                        "subgroupSizeControl"),
                                Optional.of(pascalWithMinmax),
                                null));

        RenderpearlVulkanBackendPort.ProbeResult res = port.probeIfNeeded(true);
        assertEquals(CapabilityEvaluator.BackendStatus.ACTIVE, res.decision().status());
        assertTrue(res.decision().samplerFilterMinmax());
        assertFalse(res.decision().fastHalf());
        assertEquals(BackendProfile.IMR_SSBO_MINMAX, res.decision().backendProfile());
        assertEquals("IMR_DISCRETE", res.hardwareSnapshot().architectureTier());
        assertEquals(8, res.hardwareSnapshot().translucentBatchSize());
        assertEquals(
                1,
                res.maxSamplerAnisotropy(),
                "maxSamplerAnisotropy must clamp to 1 when samplerAnisotropy feature is not enabled");
    }

    @Test
    void surfacesProbedMaxSamplerAnisotropyWhenFeatureEnabled() {
        VulkanPhysicalDeviceInfo info =
                VulkanPhysicalDeviceInfo.builder()
                        .deviceName("Test GPU")
                        .vendorId(0x10DE)
                        .deviceType(2)
                        .apiVersion((1 << 22) | (2 << 12))
                        .maxComputeSharedMemorySize(49_152)
                        .subgroupSize(32)
                        .minSubgroupSize(32)
                        .maxSubgroupSize(32)
                        .dedicatedVramBytes(8L << 30)
                        .shaderInt64(true)
                        .shaderBufferInt64Atomics(true)
                        .maxSamplerAnisotropy(8.5f)
                        .build();

        RenderpearlVulkanBackendPort port =
                new RenderpearlVulkanBackendPort(
                        new StubProbeSource(
                                true,
                                1L,
                                2L,
                                3L,
                                Set.of(
                                        "shaderInt64",
                                        "shaderBufferInt64Atomics",
                                        "samplerAnisotropy"),
                                Optional.of(info),
                                null));

        RenderpearlVulkanBackendPort.ProbeResult res = port.probeIfNeeded(true);
        assertTrue(res.decision().isActive());
        assertEquals(
                8,
                res.maxSamplerAnisotropy(),
                "ProbeResult must floor and clamp probed VulkanPhysicalDeviceInfo.maxSamplerAnisotropy");
    }

    private record StubProbeSource(
            boolean vulkanActive,
            long physHandle,
            long devHandle,
            long cmdHandle,
            Set<String> features,
            Optional<VulkanPhysicalDeviceInfo> vkInfo,
            RuntimeException probeError)
            implements RenderpearlVulkanBackendPort.BackendProbeSource {

        @Override
        public boolean isVulkanBackendActive() {
            return vulkanActive;
        }

        @Override
        public long physicalDeviceHandle() {
            return physHandle;
        }

        @Override
        public long deviceHandle() {
            return devHandle;
        }

        @Override
        public long currentCommandBufferHandle() {
            return cmdHandle;
        }

        @Override
        public Set<String> enabledFeatures() {
            return features;
        }

        @Override
        public Optional<VulkanPhysicalDeviceInfo> probeVulkanPhysicalDevice(
                boolean shaderInt64,
                boolean shaderBufferInt64Atomics,
                boolean shaderSharedInt64Atomics,
                boolean bindlessTextures,
                boolean subgroupSizeControl) {
            if (probeError != null) {
                throw probeError;
            }
            return vkInfo;
        }
    }
}
