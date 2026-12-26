package dev.voxelc.core.hardware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.testutil.HardwareProbeFixtures;
import org.junit.jupiter.api.Test;

class BackendProfileAndConfigTest {

    @Test
    void mapsHardwareProbeFixturesToThreeWiredSsboProfiles() {
        assertEquals(3, BackendProfile.values().length);
        assertEquals(
                BackendProfile.IMR_SSBO_MINMAX,
                CapabilityEvaluator.resolveProfile(HardwareProbeFixtures.pascal1070()));
        assertEquals(
                BackendProfile.IMR_SSBO_MODERN_FP16,
                CapabilityEvaluator.resolveProfile(HardwareProbeFixtures.rtx4090()));
        assertEquals(
                BackendProfile.BASELINE_SSBO,
                CapabilityEvaluator.resolveProfile(HardwareProbeFixtures.intelIrisXe32k()));
        assertEquals(
                BackendProfile.BASELINE_SSBO,
                CapabilityEvaluator.resolveProfile(HardwareProbeFixtures.armMaliTbdr()));
    }

    @Test
    void capabilityDecisionIncludesResolvedProfileAndSupportsGoldenBaselineOverride() {
        CapabilityEvaluator.CapabilityInput rtxInput =
                CapabilityEvaluator.CapabilityInput.builder()
                        .vulkanBackendAvailable(true)
                        .shaderInt64(true)
                        .shaderBufferInt64Atomics(true)
                        .shaderSharedInt64Atomics(true)
                        .bindlessTextures(true)
                        .subgroupSizeControl(true)
                        .samplerFilterMinmax(true)
                        .fastHalf(true)
                        .architectureTier(GpuArchitectureTier.IMR_DISCRETE)
                        .build();

        CapabilityEvaluator.CapabilityDecision autoDecision =
                CapabilityEvaluator.evaluate(rtxInput);
        assertEquals(BackendProfile.IMR_SSBO_MODERN_FP16, autoDecision.backendProfile());

        CapabilityEvaluator.CapabilityDecision forcedBaseline =
                CapabilityEvaluator.evaluate(
                        CapabilityEvaluator.CapabilityInput.builder()
                                .vulkanBackendAvailable(true)
                                .shaderInt64(true)
                                .shaderBufferInt64Atomics(true)
                                .shaderSharedInt64Atomics(true)
                                .samplerFilterMinmax(true)
                                .fastHalf(true)
                                .architectureTier(GpuArchitectureTier.IMR_DISCRETE)
                                .profileOverride(BackendProfile.BASELINE_SSBO)
                                .build());
        assertEquals(BackendProfile.BASELINE_SSBO, forcedBaseline.backendProfile());
    }

    @Test
    void generatesDeterministicVirtualBackendConfigSlangForEachProfile() {
        VirtualShaderOverlay baselineA =
                BackendConfigGenerator.generateOverlay(BackendProfile.BASELINE_SSBO);
        VirtualShaderOverlay baselineB =
                BackendConfigGenerator.generateOverlay(BackendProfile.BASELINE_SSBO);
        assertEquals(baselineA.contentDigest(), baselineB.contentDigest());

        String baselineSrc = baselineA.files().get(BackendConfigGenerator.BACKEND_CONFIG_PATH);
        assertFalse(baselineSrc.contains("ActiveVisBuffer"));
        assertFalse(baselineSrc.contains("ActiveLightGrid"));
        assertFalse(baselineSrc.contains("kProfileVisImage64"));
        assertFalse(baselineSrc.contains("kProfileSharedInt64Atomics"));
        assertTrue(baselineSrc.contains("typealias ActiveHiZQuery = HiZManual4Tap;"));
        assertTrue(baselineSrc.contains("typealias ActiveSubgroupMath = SubgroupGeneric;"));
        assertTrue(baselineSrc.contains("typealias ActivePrecision = PrecisionFloat;"));
        assertTrue(baselineSrc.contains("typealias ActivePackedMath = PackedMathScalar;"));
        assertTrue(baselineSrc.contains("kProfilePackedDp4a = false;"));

        VirtualShaderOverlay minmaxDp4a =
                BackendConfigGenerator.generateOverlay(BackendProfile.IMR_SSBO_MINMAX, true, true);
        String minmaxSrc = minmaxDp4a.files().get(BackendConfigGenerator.BACKEND_CONFIG_PATH);
        assertTrue(minmaxSrc.contains("typealias ActiveHiZQuery = HiZMinmaxSampler;"));
        assertTrue(minmaxSrc.contains("typealias ActiveSubgroupMath = SubgroupWave32;"));
        assertTrue(minmaxSrc.contains("typealias ActivePrecision = PrecisionFloat;"));
        assertTrue(minmaxSrc.contains("typealias ActivePackedMath = PackedMathDp4a;"));
        assertTrue(minmaxSrc.contains("kProfilePackedDp4a = true;"));

        VirtualShaderOverlay modernNoWave32 =
                BackendConfigGenerator.generateOverlay(
                        BackendProfile.IMR_SSBO_MODERN_FP16, false, false);
        String modernSrc = modernNoWave32.files().get(BackendConfigGenerator.BACKEND_CONFIG_PATH);
        assertTrue(modernSrc.contains("typealias ActiveHiZQuery = HiZMinmaxSampler;"));
        assertTrue(modernSrc.contains("typealias ActiveSubgroupMath = SubgroupGeneric;"));
        assertTrue(modernSrc.contains("typealias ActivePrecision = PrecisionFastHalf;"));
        assertNotEquals(baselineA.contentDigest(), modernNoWave32.contentDigest());
    }
}
