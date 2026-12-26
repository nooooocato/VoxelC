package dev.voxelc.core.hardware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.testutil.HardwareProbeFixtures;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for the composable classpath JSON GPU Profile cascade and resolution-aware
 * micro-scatter threshold solving.
 */
final class GpuProfileRegistryTest {

    @Test
    void cascadeAppliesDefaultTierVendorAndArchOverrides() {
        GpuProfileRegistry registry = GpuProfileRegistry.loadDefault();

        GpuProfileRegistry.GpuProfile imrNvidia =
                registry.resolve(
                        GpuArchitectureTier.IMR_DISCRETE,
                        HardwareProbeFixtures.pascal1070().vendorId(),
                        HardwareProbeFixtures.pascal1070().deviceName());
        assertTrue(imrNvidia.resolutionScaleEnabled());
        assertTrue(imrNvidia.microMaxPixelsBase() >= 16 && imrNvidia.microMaxPixelsBase() <= 20);
        assertTrue(
                imrNvidia.microCutoutMaxPixelsBase() >= 8
                        && imrNvidia.microCutoutMaxPixelsBase() <= 12);
        assertTrue(imrNvidia.microMaxPixelsCap() <= 32);

        GpuProfileRegistry.GpuProfile tbdrArm =
                registry.resolve(
                        GpuArchitectureTier.TBDR,
                        HardwareProbeFixtures.armMaliTbdr().vendorId(),
                        HardwareProbeFixtures.armMaliTbdr().deviceName());
        assertFalse(tbdrArm.resolutionScaleEnabled());
        assertTrue(tbdrArm.microMaxPixelsBase() >= 4 && tbdrArm.microMaxPixelsBase() <= 8);
        assertEquals(4, tbdrArm.microCutoutMaxPixelsBase());
        assertEquals(8, tbdrArm.microMaxPixelsCap());
    }

    @Test
    void imrScalesWithResolutionUpToHardCapWhileTbdrStaysConservative() {
        VulkanPhysicalDeviceInfo gtx1070 = HardwareProbeFixtures.pascal1070();

        AdaptiveParameterSolver.SolvedParameters imr1080p =
                AdaptiveParameterSolver.solve(gtx1070, 1920, 1080);
        AdaptiveParameterSolver.SolvedParameters imr4k =
                AdaptiveParameterSolver.solve(gtx1070, 3840, 2160);
        AdaptiveParameterSolver.SolvedParameters imr720p =
                AdaptiveParameterSolver.solve(gtx1070, 1280, 720);

        assertTrue(
                imr1080p.microMaxPixels() >= 16 && imr1080p.microMaxPixels() <= 20,
                "1080p IMR microMaxPixels should be in [16, 20], got " + imr1080p.microMaxPixels());
        assertTrue(
                imr1080p.microCutoutMaxPixels() >= 8 && imr1080p.microCutoutMaxPixels() <= 12,
                "1080p IMR microCutoutMaxPixels should be in [8, 12], got "
                        + imr1080p.microCutoutMaxPixels());
        assertTrue(imr4k.microMaxPixels() >= imr1080p.microMaxPixels());
        assertTrue(
                imr4k.microMaxPixels() <= 32,
                "4K IMR microMaxPixels must be capped <= 32 to avoid Wave32 divergence, got "
                        + imr4k.microMaxPixels());
        assertTrue(imr720p.microMaxPixels() <= imr1080p.microMaxPixels());

        VulkanPhysicalDeviceInfo mali = HardwareProbeFixtures.armMaliTbdr();
        AdaptiveParameterSolver.SolvedParameters tbdr1080p =
                AdaptiveParameterSolver.solve(mali, 1920, 1080);
        AdaptiveParameterSolver.SolvedParameters tbdr4k =
                AdaptiveParameterSolver.solve(mali, 3840, 2160);

        assertTrue(tbdr1080p.microMaxPixels() >= 4 && tbdr1080p.microMaxPixels() <= 8);
        assertEquals(
                tbdr1080p.microMaxPixels(),
                tbdr4k.microMaxPixels(),
                "TBDR must disable resolution scaling to avoid mobile high-DPI atomic contention");
        assertEquals(4, tbdr4k.microCutoutMaxPixels());
    }

    @Test
    void resolveMemoizesPerHardwareKeyWithoutRebuildingMaps() {
        GpuProfileRegistry registry = GpuProfileRegistry.loadDefault();
        VulkanPhysicalDeviceInfo gtx1070 = HardwareProbeFixtures.pascal1070();
        GpuProfileRegistry.GpuProfile first =
                registry.resolve(
                        GpuArchitectureTier.IMR_DISCRETE,
                        gtx1070.vendorId(),
                        0,
                        gtx1070.deviceName());
        GpuProfileRegistry.GpuProfile second =
                registry.resolve(
                        GpuArchitectureTier.IMR_DISCRETE,
                        gtx1070.vendorId(),
                        0,
                        gtx1070.deviceName());
        assertSame(first, second, "Repeated resolve() for identical hardware must hit cache");

        GpuProfileRegistry.GpuProfile tbdr =
                registry.resolve(
                        GpuArchitectureTier.TBDR,
                        HardwareProbeFixtures.armMaliTbdr().vendorId(),
                        0,
                        HardwareProbeFixtures.armMaliTbdr().deviceName());
        assertFalse(tbdr.resolutionScaleEnabled());
        assertSame(
                first,
                registry.resolve(
                        GpuArchitectureTier.IMR_DISCRETE,
                        gtx1070.vendorId(),
                        0,
                        gtx1070.deviceName()));
    }
}
