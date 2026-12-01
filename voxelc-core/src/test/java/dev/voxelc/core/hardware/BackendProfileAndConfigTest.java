package dev.voxelc.core.hardware;

import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.testutil.HardwareProbeFixtures;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackendProfileAndConfigTest {

    @Test
    void mapsHardwareProbeFixturesToDiscreteBackendProfiles() {
        assertEquals(BackendProfile.BASELINE_SSBO,
                CapabilityEvaluator.resolveProfile(HardwareProbeFixtures.pascal1070()));
        assertEquals(BackendProfile.IMR_MODERN_FP16,
                CapabilityEvaluator.resolveProfile(HardwareProbeFixtures.rtx4090()));
        assertEquals(BackendProfile.BASELINE_SSBO,
                CapabilityEvaluator.resolveProfile(HardwareProbeFixtures.intelIrisXe32k()));
        assertEquals(BackendProfile.TBDR_LOW_BANDWIDTH,
                CapabilityEvaluator.resolveProfile(HardwareProbeFixtures.armMaliTbdr()));

        VulkanPhysicalDeviceInfo image64Minmax = VulkanPhysicalDeviceInfo.builder()
                .deviceName("NVIDIA GeForce RTX 3070")
                .vendorId(0x10DE)
                .deviceType(2)
                .apiVersion((1 << 22) | (3 << 12))
                .shaderInt64(true)
                .shaderBufferInt64Atomics(true)
                .samplerFilterMinmax(true)
                .extensions(java.util.Set.of("VK_EXT_shader_image_atomic_int64"))
                .build();
        assertEquals(BackendProfile.IMR_IMAGE64_MINMAX,
                CapabilityEvaluator.resolveProfile(image64Minmax));
    }

    @Test
    void capabilityDecisionIncludesResolvedProfileAndSupportsGoldenBaselineOverride() {
        CapabilityEvaluator.CapabilityInput rtxInput = CapabilityEvaluator.CapabilityInput.builder()
                .vulkanBackendAvailable(true)
                .shaderInt64(true)
                .shaderBufferInt64Atomics(true)
                .shaderSharedInt64Atomics(true)
                .bindlessTextures(true)
                .subgroupSizeControl(true)
                .samplerFilterMinmax(true)
                .fastHalf(true)
                .architectureTier(GpuArchitectureTier.IMR_DISCRETE)
                .imageInt64Atomics(true)
                .build();

        CapabilityEvaluator.CapabilityDecision autoDecision = CapabilityEvaluator.evaluate(rtxInput);
        assertEquals(BackendProfile.IMR_MODERN_FP16, autoDecision.backendProfile());

        CapabilityEvaluator.CapabilityDecision forcedBaseline = CapabilityEvaluator.evaluate(
                CapabilityEvaluator.CapabilityInput.builder()
                        .vulkanBackendAvailable(true)
                        .shaderInt64(true)
                        .shaderBufferInt64Atomics(true)
                        .shaderSharedInt64Atomics(true)
                        .samplerFilterMinmax(true)
                        .fastHalf(true)
                        .architectureTier(GpuArchitectureTier.IMR_DISCRETE)
                        .imageInt64Atomics(true)
                        .profileOverride(BackendProfile.BASELINE_SSBO)
                        .build());
        assertEquals(BackendProfile.BASELINE_SSBO, forcedBaseline.backendProfile());
    }

    @Test
    void generatesDeterministicVirtualBackendConfigSlangForEachProfile() {
        VirtualShaderOverlay baselineA = BackendConfigGenerator.generateOverlay(BackendProfile.BASELINE_SSBO);
        VirtualShaderOverlay baselineB = BackendConfigGenerator.generateOverlay(BackendProfile.BASELINE_SSBO);
        assertEquals(baselineA.contentDigest(), baselineB.contentDigest());

        String baselineSrc = baselineA.files().get(BackendConfigGenerator.BACKEND_CONFIG_PATH);
        assertTrue(baselineSrc.contains("typealias ActiveVisBuffer = VisBufferSsbo;"));
        assertTrue(baselineSrc.contains("typealias ActiveHiZQuery = HiZManual4Tap;"));
        assertTrue(baselineSrc.contains("typealias ActiveSubgroupMath = SubgroupGeneric;"));
        assertTrue(baselineSrc.contains("typealias ActivePrecision = PrecisionFloat;"));
        assertTrue(baselineSrc.contains("typealias ActiveLightGrid = LightGridSsbo;"));
        assertTrue(baselineSrc.contains("typealias ActivePackedMath = PackedMathScalar;"));

        VirtualShaderOverlay modern = BackendConfigGenerator.generateOverlay(BackendProfile.IMR_MODERN_FP16);
        String modernSrc = modern.files().get(BackendConfigGenerator.BACKEND_CONFIG_PATH);
        assertTrue(modernSrc.contains("typealias ActiveVisBuffer = VisBufferImageR64;"));
        assertTrue(modernSrc.contains("typealias ActiveHiZQuery = HiZMinmaxSampler;"));
        assertTrue(modernSrc.contains("typealias ActiveSubgroupMath = SubgroupWave32;"));
        assertTrue(modernSrc.contains("typealias ActivePrecision = PrecisionFastHalf;"));
        assertNotEquals(baselineA.contentDigest(), modern.contentDigest());

        VirtualShaderOverlay tbdr = BackendConfigGenerator.generateOverlay(BackendProfile.TBDR_LOW_BANDWIDTH);
        String tbdrSrc = tbdr.files().get(BackendConfigGenerator.BACKEND_CONFIG_PATH);
        assertTrue(tbdrSrc.contains("typealias ActiveVisBuffer = VisBufferSsbo;"));
        assertTrue(tbdrSrc.contains("typealias ActivePrecision = PrecisionFastHalf;"));
        assertFalse(BackendProfile.TBDR_LOW_BANDWIDTH.usesImage64VisBuffer());
    }
}
