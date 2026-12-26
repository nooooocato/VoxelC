package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import dev.voxelc.core.vulkan.compute.DescriptorPlanBuilder;
import org.junit.jupiter.api.Test;

/**
 * Validates that every {@link DescriptorPlan.DescriptorBinding} across all 15 {@link ComputePassId}
 * passes resolves cleanly via {@link VulkanFrameExecutor}'s {@code DescriptorPlan}-driven binder,
 * and verifies {@link DescriptorPlanBuilder} negative validation contracts.
 */
final class DescriptorPlanResolutionTest {

    @Test
    void allComputePassDescriptorPlanBindingsAreRecognized() {
        for (ComputePassId pass : ComputePassId.values()) {
            for (DescriptorPlan.DescriptorBinding binding : pass.descriptorPlan().bindings()) {
                assertTrue(
                        VulkanFrameExecutor.isKnownDescriptorBinding(binding),
                        "Unrecognized binding " + binding + " in pass " + pass);
            }
        }
    }

    @Test
    void descriptorPlanBuilderRejectsSet0GlobalsOrderingDuplicatesAndMisalignedPushConstants() {
        // Reject Set 0 global resources in Set 1 push DescriptorPlan
        assertThrows(
                IllegalArgumentException.class,
                () -> DescriptorPlan.builder().ssbo(EngineGraphResource.U_FRAME));
        assertThrows(
                IllegalArgumentException.class,
                () -> DescriptorPlan.builder().ssbo(EngineGraphResource.QUADS));
        assertThrows(
                IllegalArgumentException.class,
                () -> DescriptorPlan.builder().sampler(EngineGraphResource.BLOCK_ATLAS));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        DescriptorPlan.builder()
                                .storageImage(
                                        EngineGraphResource.LIGHTMAP,
                                        ResourceAccessMode.WRITE_STORAGE));

        // Reject wrong resource kinds and invalid Hi-Z mip slot
        assertThrows(
                IllegalArgumentException.class,
                () -> DescriptorPlan.builder().ssbo(EngineGraphResource.HIZ_PYRAMID));
        assertThrows(
                IllegalArgumentException.class,
                () -> DescriptorPlan.builder().sampler(EngineGraphResource.VIS_BUFFER));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        DescriptorPlan.builder()
                                .storageImage(
                                        EngineGraphResource.VIS_BUFFER,
                                        ResourceAccessMode.WRITE_STORAGE));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        DescriptorPlan.builder()
                                .hiZMipStorageImage(
                                        DescriptorPlan.SubresourceSlot.FULL,
                                        ResourceAccessMode.WRITE_STORAGE));

        // Enforce strict SSBO -> sampler -> storageImage ordering
        assertThrows(
                IllegalStateException.class,
                () ->
                        DescriptorPlan.builder()
                                .sampler(EngineGraphResource.HIZ_PYRAMID)
                                .ssbo(EngineGraphResource.VIS_BUFFER));
        assertThrows(
                IllegalStateException.class,
                () ->
                        DescriptorPlan.builder()
                                .storageImage(
                                        EngineGraphResource.OUT_COLOR,
                                        ResourceAccessMode.WRITE_STORAGE)
                                .ssbo(EngineGraphResource.VIS_BUFFER));
        assertThrows(
                IllegalStateException.class,
                () ->
                        DescriptorPlan.builder()
                                .storageImage(
                                        EngineGraphResource.OUT_COLOR,
                                        ResourceAccessMode.WRITE_STORAGE)
                                .sampler(EngineGraphResource.HIZ_PYRAMID));

        // Reject duplicate binding names
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        DescriptorPlan.builder()
                                .ssbo(EngineGraphResource.VIS_BUFFER)
                                .ssbo(EngineGraphResource.VIS_BUFFER));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        DescriptorPlan.builder()
                                .sampler(EngineGraphResource.HIZ_PYRAMID)
                                .sampler(EngineGraphResource.HIZ_PYRAMID));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        DescriptorPlan.builder()
                                .hiZMipStorageImage(
                                        DescriptorPlan.SubresourceSlot.HIZ_DST_MIP_0,
                                        ResourceAccessMode.WRITE_STORAGE)
                                .hiZMipStorageImage(
                                        DescriptorPlan.SubresourceSlot.HIZ_DST_MIP_0,
                                        ResourceAccessMode.WRITE_STORAGE));

        // Reject negative or non-4B-aligned push constant sizes
        assertThrows(
                IllegalArgumentException.class, () -> DescriptorPlan.builder().pushConstants(-4));
        assertThrows(
                IllegalArgumentException.class, () -> DescriptorPlan.builder().pushConstants(1));
        assertThrows(
                IllegalArgumentException.class, () -> DescriptorPlan.builder().pushConstants(6));
    }
}
