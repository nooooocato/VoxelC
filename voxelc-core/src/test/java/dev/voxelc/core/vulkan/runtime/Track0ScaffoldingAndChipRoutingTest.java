package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.hardware.GpuArchitectureTier;
import dev.voxelc.core.hardware.GpuProfileRegistry;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.core.rendergraph.RuntimeResourceStateTracker;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import dev.voxelc.testutil.HardwareProbeFixtures;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkSpecializationInfo;

/**
 * Unit tests for Track 0 Phase 1 Task 2: 5-level intra-generation chip routing ({@code default ->
 * tier -> vendor -> arch -> chip}), dynamic {@code count > 0} Set-0 descriptor pool sizing,
 * exhaustive {@code switch(res)} resolution, {@code VK_ACCESS_2_UNIFORM_READ_BIT} Sync2 barriers,
 * widened {@link PushDescriptorWriter} scratch arrays, and explicit {@link
 * SpecializationConstants#constantIds()}.
 */
final class Track0ScaffoldingAndChipRoutingTest {

    @Test
    void fiveLevelChipCascadeDistinguishesIntraGenPascalAndTuringDies() {
        GpuProfileRegistry registry = GpuProfileRegistry.loadDefault();
        assertTrue(
                registry.chipProfileCount() <= 12,
                "Chip profile JSON files must stay <= 12 per [DEC-20261207-06]");

        VulkanPhysicalDeviceInfo gp104 = HardwareProbeFixtures.pascal1070();
        GpuProfileRegistry.GpuProfile gp104Profile =
                registry.resolve(
                        GpuArchitectureTier.IMR_DISCRETE,
                        gp104.vendorId(),
                        gp104.deviceId(),
                        gp104.deviceName());
        assertEquals("nvidia_gp104", gp104Profile.chipCluster());
        assertFalse(
                gp104Profile.fastHalfEnabled(),
                "GP104 sm_61 has 1:64 FP16 and must disable fastHalf");
        assertEquals(64, gp104Profile.maxFusedShadingVgprs());
        assertEquals(BackendProfile.IMR_SSBO_MINMAX, CapabilityEvaluator.resolveProfile(gp104));

        VulkanPhysicalDeviceInfo gp100 = HardwareProbeFixtures.pascalP100();
        GpuProfileRegistry.GpuProfile gp100Profile =
                registry.resolve(
                        GpuArchitectureTier.IMR_DISCRETE,
                        gp100.vendorId(),
                        gp100.deviceId(),
                        gp100.deviceName());
        assertEquals("nvidia_gp100", gp100Profile.chipCluster());
        assertTrue(
                gp100Profile.fastHalfEnabled(),
                "GP100 sm_60 has 2:1 native FP16 and enables fastHalf");
        assertEquals(64, gp100Profile.maxFusedShadingVgprs());
        assertEquals(
                BackendProfile.IMR_SSBO_MODERN_FP16, CapabilityEvaluator.resolveProfile(gp100));

        VulkanPhysicalDeviceInfo tu116 = HardwareProbeFixtures.turingTu116();
        GpuProfileRegistry.GpuProfile tu116Profile =
                registry.resolve(
                        GpuArchitectureTier.IMR_DISCRETE,
                        tu116.vendorId(),
                        tu116.deviceId(),
                        tu116.deviceName());
        assertEquals("nvidia_tu116", tu116Profile.chipCluster());
        assertTrue(tu116Profile.fastHalfEnabled());
        assertEquals(96, tu116Profile.maxFusedShadingVgprs());
        assertFalse(tu116Profile.hasHardwareRtOrTensor(), "TU116 lacks Tensor/RT cores");
        assertEquals(
                BackendProfile.IMR_SSBO_MODERN_FP16, CapabilityEvaluator.resolveProfile(tu116));

        VulkanPhysicalDeviceInfo tu106 = HardwareProbeFixtures.turingTu106();
        GpuProfileRegistry.GpuProfile tu106Profile =
                registry.resolve(
                        GpuArchitectureTier.IMR_DISCRETE,
                        tu106.vendorId(),
                        tu106.deviceId(),
                        tu106.deviceName());
        assertEquals("nvidia_tu106", tu106Profile.chipCluster());
        assertTrue(tu106Profile.fastHalfEnabled());
        assertEquals(96, tu106Profile.maxFusedShadingVgprs());
        assertTrue(tu106Profile.hasHardwareRtOrTensor(), "TU106 carries Tensor/RT cores");
        assertEquals(
                BackendProfile.IMR_SSBO_MODERN_FP16, CapabilityEvaluator.resolveProfile(tu106));

        // Volta GV100 (0x1D81 TITAN V) must not be misclassified as consumer Pascal GP104
        GpuProfileRegistry.GpuProfile gv100Profile =
                registry.resolve(
                        GpuArchitectureTier.IMR_DISCRETE, 0x10DE, 0x1D81, "NVIDIA TITAN V");
        assertEquals("generic", gv100Profile.chipCluster());
        assertTrue(
                gv100Profile.fastHalfEnabled(),
                "Volta GV100 has native 2:1 FP16 and must not fall into GP104");

        // Ampere GA100 (0x20B0 A100) must not be misclassified as Turing TU116
        GpuProfileRegistry.GpuProfile ga100Profile =
                registry.resolve(
                        GpuArchitectureTier.IMR_DISCRETE, 0x10DE, 0x20B0, "NVIDIA A100-SXM4-40GB");
        assertEquals("generic", ga100Profile.chipCluster());
        assertTrue(ga100Profile.fastHalfEnabled());
    }

    @Test
    void engineGlobalDescriptorSetEmitsOnlyPositivePoolCountsAndExhaustiveImageResolution() {
        List<EngineGlobalDescriptorSet.PoolSizeSpec> currentSizes =
                EngineGlobalDescriptorSet.describePoolSizes();
        assertEquals(
                3,
                currentSizes.size(),
                "Set 0 uses UBO (0..2) + SSBO (3..15) + COMBINED_IMAGE_SAMPLER (16..17)");
        for (EngineGlobalDescriptorSet.PoolSizeSpec ps : currentSizes) {
            assertTrue(
                    ps.descriptorCount() > 0, "VkDescriptorPoolSize descriptorCount must be > 0");
        }
        assertTrue(
                currentSizes.stream()
                        .anyMatch(s ->
                                s.descriptorType() == VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                                        && s.descriptorCount()
                                                == 3 * EngineGlobalDescriptorSet.TOTAL_SET_SLOTS));
        assertTrue(
                currentSizes.stream()
                        .anyMatch(s ->
                                s.descriptorType() == VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                                        && s.descriptorCount()
                                                == 13 * EngineGlobalDescriptorSet.TOTAL_SET_SLOTS));

        // Simulate Stage 1 flipping bindings 0..2 to UNIFORM_BUFFER
        List<EngineGlobalDescriptorSet.BindingSpec> stage1Bindings = new ArrayList<>();
        for (EngineGlobalDescriptorSet.BindingSpec spec :
                EngineGlobalDescriptorSet.describeBindings()) {
            int type =
                    spec.binding() <= 2
                            ? VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                            : spec.descriptorType();
            stage1Bindings.add(
                    new EngineGlobalDescriptorSet.BindingSpec(
                            spec.binding(), type, spec.stageFlags(), spec.resource()));
        }
        List<EngineGlobalDescriptorSet.PoolSizeSpec> stage1Sizes =
                EngineGlobalDescriptorSet.describePoolSizes(stage1Bindings);
        assertEquals(3, stage1Sizes.size());
        assertTrue(
                stage1Sizes.stream()
                        .anyMatch(s ->
                                s.descriptorType() == VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                                        && s.descriptorCount()
                                                == 3 * EngineGlobalDescriptorSet.TOTAL_SET_SLOTS));
        assertTrue(stage1Sizes.stream().allMatch(s -> s.descriptorCount() > 0));

        // FrameResourceTable rejects silent 0L Set-0 sampled image bindings and routes
        // BLOCK_ATLAS/LIGHTMAP directly
        FrameResourceTable table = new FrameResourceTable(EngineGraphResource.COUNT);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        table.bindImage(
                                EngineGraphResource.BLOCK_ATLAS,
                                0L,
                                0L,
                                12L,
                                VK10.VK_IMAGE_LAYOUT_GENERAL,
                                1,
                                VK10.VK_IMAGE_ASPECT_COLOR_BIT));
        table.bindImage(
                EngineGraphResource.BLOCK_ATLAS,
                0L,
                11L,
                12L,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                1,
                VK10.VK_IMAGE_ASPECT_COLOR_BIT);
        table.bindImage(
                EngineGraphResource.LIGHTMAP,
                0L,
                21L,
                22L,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                1,
                VK10.VK_IMAGE_ASPECT_COLOR_BIT);
        assertEquals(11L, table.imageView(EngineGraphResource.BLOCK_ATLAS.ordinal()));
        assertEquals(21L, table.imageView(EngineGraphResource.LIGHTMAP.ordinal()));
    }

    @Test
    void sync2BarriersEmitUniformReadBitForUniformCapableBuffers() {
        assertEquals(
                VK13.VK_ACCESS_2_UNIFORM_READ_BIT, ResourceAccessMode.READ_UNIFORM.accessMask());
        assertEquals(
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                ResourceAccessMode.READ_UNIFORM.stageMask());

        RuntimeResourceStateTracker tracker = new RuntimeResourceStateTracker();
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        sink.onPassBoundary("publish_test", true);
        tracker.recordTransferBufferWrite(EngineGraphResource.U_FRAME.ordinal());
        assertTrue(tracker.publishTransferBuffersToCompute(sink, sink.handleTable()));

        RecordingRenderGraphCommandSink.RecordedBufferBarrier uFrameBarrier =
                sink.findBufferBarrier("publish_test", EngineGraphResource.U_FRAME);
        assertTrue(
                (uFrameBarrier.dstAccessMask() & VK13.VK_ACCESS_2_UNIFORM_READ_BIT) != 0L,
                "U_FRAME TRANSFER->COMPUTE barrier must include VK_ACCESS_2_UNIFORM_READ_BIT for LDC cache coherency");

        // Coalescing READ_UNIFORM, READ_STORAGE, and READ_STORAGE_AND_UNIFORM must stay symmetric
        // and read-only
        assertEquals(
                ResourceAccessMode.READ_STORAGE_AND_UNIFORM,
                ResourceAccessMode.READ_UNIFORM.coalesceIntraPass(ResourceAccessMode.READ_STORAGE));
        assertEquals(
                ResourceAccessMode.READ_STORAGE_AND_UNIFORM,
                ResourceAccessMode.READ_STORAGE.coalesceIntraPass(ResourceAccessMode.READ_UNIFORM));
        assertEquals(
                ResourceAccessMode.READ_STORAGE_AND_UNIFORM,
                ResourceAccessMode.READ_UNIFORM.coalesceIntraPass(
                        ResourceAccessMode.READ_STORAGE_AND_UNIFORM));
        assertEquals(
                ResourceAccessMode.READ_STORAGE_AND_UNIFORM,
                ResourceAccessMode.READ_STORAGE_AND_UNIFORM.coalesceIntraPass(
                        ResourceAccessMode.READ_UNIFORM));
        assertEquals(
                ResourceAccessMode.READ_STORAGE_AND_UNIFORM,
                ResourceAccessMode.READ_STORAGE.coalesceIntraPass(
                        ResourceAccessMode.READ_STORAGE_AND_UNIFORM));
        assertEquals(
                ResourceAccessMode.READ_STORAGE_AND_UNIFORM,
                ResourceAccessMode.READ_STORAGE_AND_UNIFORM.coalesceIntraPass(
                        ResourceAccessMode.READ_STORAGE));
    }

    @Test
    void pushDescriptorWriterSupports16SamplersAnd16StorageImagesAndSpecConstantsUseExplicitIds() {
        PushDescriptorWriter.DescriptorScratch scratch = PushDescriptorWriter.scratch();
        for (int i = 0; i < 16; i++) {
            scratch.sampler(100L + i, 200L + i, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            scratch.storageImg(300L + i);
        }
        assertEquals(16, scratch.samplerCount);
        assertEquals(16, scratch.storageImgCount);
        assertEquals(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, scratch.samplerLayout(15));

        int[] ids = SpecializationConstants.constantIds();
        assertArrayEquals(
                new int[] {
                    SpecializationConstants.ID_HEAVY_TILE_CHUNK_QUADS,
                    SpecializationConstants.ID_ENABLE_TILE_LIGHTS,
                    SpecializationConstants.ID_ENABLE_DIAG_COUNTERS,
                    SpecializationConstants.ID_ENABLE_TIER_A_TEXTURES,
                    SpecializationConstants.ID_ENABLE_STATIC_BINDLESS,
                    SpecializationConstants.ID_DEBUG_VIEW_MODE
                },
                ids);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSpecializationInfo info =
                    SpecializationConstants.DEFAULT.toVkSpecializationInfo(stack);
            assertEquals(ids.length, info.mapEntryCount());
            for (int i = 0; i < ids.length; i++) {
                assertEquals(ids[i], info.pMapEntries().get(i).constantID());
            }
        }
    }
}
