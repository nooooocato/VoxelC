package dev.voxelc.core.hardware;

import dev.voxelc.testutil.HardwareProbeFixtures;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.EXTSubgroupSizeControl;
import org.lwjgl.vulkan.VK10;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HardwareProbingAndMatchingTest {

    @Test
    void gatesSubgroupSizeControlOnVk13OrExtension() {
        int vk12 = VK10.VK_MAKE_API_VERSION(0, 1, 2, 0);
        int vk13 = VK10.VK_MAKE_API_VERSION(0, 1, 3, 0);

        assertFalse(VulkanPhysicalDeviceProber.shouldQuerySubgroupSizeControl(vk12, Set.of()));
        assertTrue(VulkanPhysicalDeviceProber.shouldQuerySubgroupSizeControl(
                vk12, Set.of(EXTSubgroupSizeControl.VK_EXT_SUBGROUP_SIZE_CONTROL_EXTENSION_NAME)
        ));
        assertTrue(VulkanPhysicalDeviceProber.shouldQuerySubgroupSizeControl(vk13, Set.of()));
        assertEquals("1.3.0", VulkanPhysicalDeviceProber.formatApiVersion(vk13));
    }

    @Test
    void openClProberDegradesGracefullyOnLinkageErrors() {
        assertTrue(OpenClDeviceProber.probeWith(() -> {
            throw new UnsatisfiedLinkError("OpenCL.dll not found");
        }).isEmpty());

        assertTrue(OpenClDeviceProber.probeWith(() -> {
            throw new NoClassDefFoundError("org/lwjgl/opencl/CL10");
        }).isEmpty());

        assertTrue(OpenClDeviceProber.probeWith(() -> {
            throw new RuntimeException("ICD failure");
        }).isEmpty());
    }

    @Test
    void matchesDevicesByStrictPriorityUuidLuidBdfVendorName() {
        VulkanPhysicalDeviceInfo vk = HardwareProbeFixtures.rtx4090();

        OpenClDeviceInfo byName = new OpenClDeviceInfo(
                "GeForce RTX 4090", vk.vendorId(), 120, 49152, vk.dedicatedVramBytes(),
                null, null, null
        );
        OpenClDeviceInfo byBdf = new OpenClDeviceInfo(
                "Other", vk.vendorId(), 122, 49152, vk.dedicatedVramBytes(),
                null, null, vk.pciBusInfo()
        );
        OpenClDeviceInfo byLuid = new OpenClDeviceInfo(
                "Other", vk.vendorId(), 124, 49152, vk.dedicatedVramBytes(),
                null, vk.deviceLuid(), null
        );
        OpenClDeviceInfo byUuid = new OpenClDeviceInfo(
                "Other", vk.vendorId(), 128, 49152, vk.dedicatedVramBytes(),
                vk.deviceUuid(), null, null
        );

        VulkanOpenClDeviceMatcher.MatchResult uuidMatch =
                VulkanOpenClDeviceMatcher.match(vk, List.of(byName, byBdf, byLuid, byUuid));
        assertEquals(VulkanOpenClDeviceMatcher.MatchStrategy.UUID, uuidMatch.strategy());
        assertEquals(128, uuidMatch.matchedDevice().orElseThrow().computeUnits());

        VulkanOpenClDeviceMatcher.MatchResult luidMatch =
                VulkanOpenClDeviceMatcher.match(vk, List.of(byName, byBdf, byLuid));
        assertEquals(VulkanOpenClDeviceMatcher.MatchStrategy.LUID, luidMatch.strategy());
        assertEquals(124, luidMatch.matchedDevice().orElseThrow().computeUnits());

        VulkanOpenClDeviceMatcher.MatchResult bdfMatch =
                VulkanOpenClDeviceMatcher.match(vk, List.of(byName, byBdf));
        assertEquals(VulkanOpenClDeviceMatcher.MatchStrategy.PCI_BDF, bdfMatch.strategy());
        assertEquals(122, bdfMatch.matchedDevice().orElseThrow().computeUnits());

        VulkanOpenClDeviceMatcher.MatchResult nameMatch =
                VulkanOpenClDeviceMatcher.match(vk, List.of(byName));
        assertEquals(VulkanOpenClDeviceMatcher.MatchStrategy.VENDOR_AND_NAME, nameMatch.strategy());
        assertEquals(120, nameMatch.matchedDevice().orElseThrow().computeUnits());

        VulkanOpenClDeviceMatcher.MatchResult noMatch =
                VulkanOpenClDeviceMatcher.match(vk, List.of(new OpenClDeviceInfo(
                        "AMD Radeon RX 7900", 0x1002, 96, 65536, 24L << 30, null, null, null
                )));
        assertEquals(VulkanOpenClDeviceMatcher.MatchStrategy.NONE, noMatch.strategy());
        assertTrue(noMatch.matchedDevice().isEmpty());
    }
}
