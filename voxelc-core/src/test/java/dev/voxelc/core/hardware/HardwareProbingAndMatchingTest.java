package dev.voxelc.core.hardware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.ARMShaderCoreBuiltins;
import org.lwjgl.vulkan.EXTSubgroupSizeControl;
import org.lwjgl.vulkan.KHRShaderIntegerDotProduct;
import org.lwjgl.vulkan.NVShaderSmBuiltins;
import org.lwjgl.vulkan.VK10;

class HardwareProbingAndMatchingTest {

    @Test
    void gatesSubgroupSizeControlOnVk13OrExtension() {
        int vk12 = VK10.VK_MAKE_API_VERSION(0, 1, 2, 0);
        int vk13 = VK10.VK_MAKE_API_VERSION(0, 1, 3, 0);

        assertFalse(VulkanPhysicalDeviceProber.shouldQuerySubgroupSizeControl(vk12, Set.of()));
        assertTrue(
                VulkanPhysicalDeviceProber.shouldQuerySubgroupSizeControl(
                        vk12,
                        Set.of(
                                EXTSubgroupSizeControl
                                        .VK_EXT_SUBGROUP_SIZE_CONTROL_EXTENSION_NAME)));
        assertTrue(VulkanPhysicalDeviceProber.shouldQuerySubgroupSizeControl(vk13, Set.of()));
        assertEquals("1.3.0", VulkanPhysicalDeviceProber.formatApiVersion(vk13));
    }

    @Test
    void gatesPureVulkanNativeComputeUnitAndDp4aExtensions() {
        int vk12 = VK10.VK_MAKE_API_VERSION(0, 1, 2, 0);
        int vk13 = VK10.VK_MAKE_API_VERSION(0, 1, 3, 0);

        assertFalse(VulkanPhysicalDeviceProber.shouldQueryNvShaderSmBuiltins(Set.of()));
        assertTrue(
                VulkanPhysicalDeviceProber.shouldQueryNvShaderSmBuiltins(
                        Set.of(NVShaderSmBuiltins.VK_NV_SHADER_SM_BUILTINS_EXTENSION_NAME)));

        assertFalse(VulkanPhysicalDeviceProber.shouldQueryArmShaderCoreBuiltins(Set.of()));
        assertTrue(
                VulkanPhysicalDeviceProber.shouldQueryArmShaderCoreBuiltins(
                        Set.of(ARMShaderCoreBuiltins.VK_ARM_SHADER_CORE_BUILTINS_EXTENSION_NAME)));

        assertFalse(VulkanPhysicalDeviceProber.shouldQueryIntegerDotProduct(vk12, Set.of()));
        assertTrue(
                VulkanPhysicalDeviceProber.shouldQueryIntegerDotProduct(
                        vk12,
                        Set.of(
                                KHRShaderIntegerDotProduct
                                        .VK_KHR_SHADER_INTEGER_DOT_PRODUCT_EXTENSION_NAME)));
        assertTrue(VulkanPhysicalDeviceProber.shouldQueryIntegerDotProduct(vk13, Set.of()));
    }

    @Test
    void resolvesUnifiedComputeUnitsAndPackedDp4aWithoutOpenCl() {
        assertEquals(15, VulkanPhysicalDeviceProber.resolveComputeUnits(15, 0, 0));
        assertEquals(60, VulkanPhysicalDeviceProber.resolveComputeUnits(0, 60, 0));
        assertEquals(16, VulkanPhysicalDeviceProber.resolveComputeUnits(0, 0, 16));
        assertEquals(0, VulkanPhysicalDeviceProber.resolveComputeUnits(0, 0, 0));

        assertTrue(VulkanPhysicalDeviceProber.resolveHasPackedDp4a(true, true, true, true));
        assertFalse(VulkanPhysicalDeviceProber.resolveHasPackedDp4a(false, true, true, true));
        assertFalse(VulkanPhysicalDeviceProber.resolveHasPackedDp4a(true, true, false, true));
        assertFalse(VulkanPhysicalDeviceProber.resolveHasPackedDp4a(true, false, false, false));

        VulkanPhysicalDeviceInfo gp104 =
                VulkanPhysicalDeviceInfo.builder()
                        .deviceName("NVIDIA GeForce GTX 1070")
                        .vendorId(0x10DE)
                        .deviceId(0x1B81)
                        .computeUnits(15)
                        .shaderWarpsPerSM(64)
                        .hasPackedDp4a(true)
                        .build();
        assertEquals(15, gp104.computeUnits());
        assertEquals(64, gp104.shaderWarpsPerSM());
        assertTrue(gp104.hasPackedDp4a());
    }
}
