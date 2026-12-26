package dev.voxelc.core.vulkan.compute;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import org.junit.jupiter.api.Test;

class ComputeDispatchAndDescriptorPlanTest {

    @Test
    void enforcesStrictSet1OrderingAndRejectsSet0GlobalsInBuilder() {
        DescriptorPlan plan =
                DescriptorPlan.builder()
                        .ssbo(EngineGraphResource.TILE_COUNTS)
                        .ssbo(EngineGraphResource.VIS_BUFFER, ResourceAccessMode.WRITE_STORAGE)
                        .sampler(EngineGraphResource.HIZ_PYRAMID)
                        .storageImage(
                                EngineGraphResource.OUT_COLOR, ResourceAccessMode.WRITE_STORAGE)
                        .pushConstants(16)
                        .bindless(true)
                        .build();

        assertEquals(2, plan.ssboCount());
        assertEquals(1, plan.samplerCount());
        assertEquals(1, plan.storageImageCount());
        assertEquals(4, plan.totalBindings());
        assertEquals(16, plan.pushConstantBytes());
        assertTrue(plan.usesBindless());

        // Builder rejects Set 0 global resources in Set 1 push plans
        assertThrows(
                IllegalArgumentException.class,
                () -> DescriptorPlan.builder().ssbo(EngineGraphResource.U_FRAME));
        assertThrows(
                IllegalArgumentException.class,
                () -> DescriptorPlan.builder().sampler(EngineGraphResource.BLOCK_ATLAS));

        // Builder rejects out-of-order declarations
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
                                .sampler(EngineGraphResource.HIZ_PYRAMID));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        DescriptorPlan.builder()
                                .ssbo(EngineGraphResource.VIS_BUFFER)
                                .ssbo(EngineGraphResource.VIS_BUFFER));
        assertThrows(
                IllegalArgumentException.class, () -> DescriptorPlan.builder().pushConstants(6));
    }

    @Test
    void definesAll18ComputePassesWithMinimalSet1PushDescriptors() {
        assertEquals(18, ComputePassId.values().length);
        assertPassSchema(ComputePassId.CLEAR, 7, 0, 0, 0, false);
        assertPassSchema(ComputePassId.QUAD_SETUP, 9, 1, 0, 0, false);
        assertPassSchema(ComputePassId.QUAD_SETUP_GENERAL, 9, 1, 0, 0, false);
        assertPassSchema(ComputePassId.RASTER_MICRO_CUTOUT, 6, 0, 0, 0, true);
        assertPassSchema(ComputePassId.QUAD_SETUP_DYNAMIC, 7, 0, 0, 8, true);
        assertPassSchema(ComputePassId.TILE_PREFIX_SUM, 10, 0, 0, 0, false);
        assertPassSchema(ComputePassId.TILE_SCATTER, 4, 0, 0, 0, false);
        assertPassSchema(ComputePassId.RASTER_LARRABEE, 7, 0, 0, 0, false);
        assertPassSchema(ComputePassId.RASTER_LARRABEE_CUTOUT, 7, 0, 0, 0, true);
        assertPassSchema(ComputePassId.HIZ_BUILD_PASS_A, 1, 0, 5, 24, false);
        assertPassSchema(ComputePassId.HIZ_BUILD_PASS_B, 0, 1, 7, 24, false);
        assertPassSchema(ComputePassId.SEED_VANILLA_SOLID, 0, 2, 2, 0, false);
        assertPassSchema(ComputePassId.TILE_CLASSIFY, 4, 0, 0, 0, false);
        assertPassSchema(ComputePassId.BLIT_VOXEL, 2, 0, 2, 0, true);
        assertPassSchema(ComputePassId.BLIT_GENERAL, 3, 0, 2, 0, true);
        assertPassSchema(ComputePassId.ENV_SKY_CLOUDS, 1, 1, 2, 0, true);
        assertPassSchema(ComputePassId.DEBUG_BLIT, 2, 1, 2, 0, true);
        assertPassSchema(ComputePassId.RASTER_TRANSLUCENT, 6, 1, 2, 0, true);

        assertEquals(
                ResourceAccessMode.DISJOINT_STORAGE_READ_WRITE,
                accessModeOf(ComputePassId.BLIT_VOXEL, EngineGraphResource.OUT_DEPTH));
        assertEquals(
                ResourceAccessMode.DISJOINT_STORAGE_READ_WRITE,
                accessModeOf(ComputePassId.BLIT_GENERAL, EngineGraphResource.OUT_DEPTH));
        assertEquals(
                ResourceAccessMode.READ_SAMPLED_GENERAL,
                accessModeOf(
                        ComputePassId.SEED_VANILLA_SOLID, EngineGraphResource.VANILLA_SOLID_COLOR));
        assertEquals(
                ResourceAccessMode.READ_SAMPLED_GENERAL,
                accessModeOf(
                        ComputePassId.SEED_VANILLA_SOLID, EngineGraphResource.VANILLA_SOLID_DEPTH));

        assertEquals(
                ResourceAccessMode.READ_STORAGE,
                accessModeOf(ComputePassId.TILE_PREFIX_SUM, EngineGraphResource.OCCLUDED_LIST));
        assertEquals(
                ResourceAccessMode.READ_SAMPLED,
                accessModeOf(ComputePassId.ENV_SKY_CLOUDS, EngineGraphResource.OUT_DEPTH));
        assertEquals(
                ResourceAccessMode.READ_SAMPLED,
                accessModeOf(ComputePassId.RASTER_TRANSLUCENT, EngineGraphResource.CLOUD_LAYER));

        assertTrue(ComputePassId.RASTER_LARRABEE.requireSubgroupSize32());
        assertTrue(ComputePassId.RASTER_LARRABEE_CUTOUT.requireSubgroupSize32());
        assertTrue(ComputePassId.RASTER_TRANSLUCENT.requireSubgroupSize32());
        assertFalse(ComputePassId.CLEAR.requireSubgroupSize32());
        assertFalse(ComputePassId.SEED_VANILLA_SOLID.requireSubgroupSize32());
    }

    private static ResourceAccessMode accessModeOf(
            ComputePassId passId, EngineGraphResource resource) {
        return passId.descriptorPlan().bindings().stream()
                .filter(b -> b.resource() == resource)
                .findFirst()
                .orElseThrow(() -> new AssertionError(passId + " missing resource " + resource))
                .accessMode();
    }

    private static void assertPassSchema(
            ComputePassId passId,
            int ssbos,
            int samplers,
            int images,
            int pushBytes,
            boolean bindless) {
        DescriptorPlan plan = passId.descriptorPlan();
        assertEquals(ssbos, plan.ssboCount(), passId + " ssboCount");
        assertEquals(samplers, plan.samplerCount(), passId + " samplerCount");
        assertEquals(images, plan.storageImageCount(), passId + " storageImageCount");
        assertEquals(pushBytes, plan.pushConstantBytes(), passId + " pushConstantBytes");
        assertEquals(bindless, plan.usesBindless(), passId + " usesBindless");
    }
}
