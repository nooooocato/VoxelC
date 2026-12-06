package dev.voxelc.core.vulkan.compute;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComputeDispatchAndDescriptorPlanTest {

    @Test
    void enforcesStrictSet2OrderingAndRejectsSet0GlobalsInBuilder() {
        DescriptorPlan plan = DescriptorPlan.builder()
                .ssbo(EngineGraphResource.TILE_COUNTS)
                .ssbo(EngineGraphResource.VIS_BUFFER, ResourceAccessMode.WRITE_STORAGE)
                .sampler(EngineGraphResource.HIZ_PYRAMID)
                .storageImage(EngineGraphResource.OUT_COLOR, ResourceAccessMode.WRITE_STORAGE)
                .pushConstants(16)
                .bindlessSet1(true)
                .build();

        assertEquals(2, plan.ssboCount());
        assertEquals(1, plan.samplerCount());
        assertEquals(1, plan.storageImageCount());
        assertEquals(4, plan.totalBindings());
        assertEquals(16, plan.pushConstantBytes());
        assertTrue(plan.usesBindlessSet1());

        // Builder rejects Set 0 global resources in Set 2 push plans
        assertThrows(IllegalArgumentException.class, () ->
                DescriptorPlan.builder().ssbo(EngineGraphResource.U_FRAME)
        );
        assertThrows(IllegalArgumentException.class, () ->
                DescriptorPlan.builder().sampler(EngineGraphResource.BLOCK_ATLAS)
        );

        // Builder rejects out-of-order declarations
        assertThrows(IllegalStateException.class, () ->
                DescriptorPlan.builder().sampler(EngineGraphResource.HIZ_PYRAMID).ssbo(EngineGraphResource.VIS_BUFFER)
        );
        assertThrows(IllegalStateException.class, () ->
                DescriptorPlan.builder()
                        .storageImage(EngineGraphResource.OUT_COLOR, ResourceAccessMode.WRITE_STORAGE)
                        .sampler(EngineGraphResource.HIZ_PYRAMID)
        );
        assertThrows(IllegalArgumentException.class, () ->
                DescriptorPlan.builder().ssbo(EngineGraphResource.VIS_BUFFER).ssbo(EngineGraphResource.VIS_BUFFER)
        );
        assertThrows(IllegalArgumentException.class, () ->
                DescriptorPlan.builder().pushConstants(6)
        );
    }

    @Test
    void definesAll14ComputePassesWithMinimalSet2PushDescriptors() {
        assertEquals(14, ComputePassId.values().length);
        assertPassSchema(ComputePassId.CLEAR, 7, 0, 0, 0, false);
        assertPassSchema(ComputePassId.QUAD_SETUP, 9, 1, 0, 0, false);
        assertPassSchema(ComputePassId.QUAD_SETUP_GENERAL, 9, 1, 0, 0, true);
        assertPassSchema(ComputePassId.QUAD_SETUP_DYNAMIC, 7, 0, 0, 8, true);
        assertPassSchema(ComputePassId.TILE_PREFIX_SUM, 10, 0, 0, 0, false);
        assertPassSchema(ComputePassId.TILE_SCATTER, 4, 0, 0, 0, false);
        assertPassSchema(ComputePassId.RASTER_LARRABEE, 7, 0, 0, 0, false);
        assertPassSchema(ComputePassId.RASTER_LARRABEE_CUTOUT, 7, 0, 0, 0, true);
        assertPassSchema(ComputePassId.HIZ_BUILD, 1, 0, 8, 24, false);
        assertPassSchema(ComputePassId.BLIT_VOXEL, 2, 0, 2, 0, true);
        assertPassSchema(ComputePassId.BLIT_GENERAL, 2, 0, 2, 0, true);
        assertPassSchema(ComputePassId.ENV_SKY_CLOUDS, 1, 0, 3, 0, true);
        assertPassSchema(ComputePassId.DEBUG_BLIT, 2, 1, 2, 0, false);
        assertPassSchema(ComputePassId.RASTER_TRANSLUCENT, 6, 0, 3, 0, true);

        assertTrue(ComputePassId.RASTER_LARRABEE.requireSubgroupSize32());
        assertTrue(ComputePassId.RASTER_LARRABEE_CUTOUT.requireSubgroupSize32());
        assertTrue(ComputePassId.RASTER_TRANSLUCENT.requireSubgroupSize32());
        assertFalse(ComputePassId.CLEAR.requireSubgroupSize32());
    }

    private static void assertPassSchema(
            ComputePassId passId,
            int ssbos,
            int samplers,
            int images,
            int pushBytes,
            boolean bindless
    ) {
        DescriptorPlan plan = passId.descriptorPlan();
        assertEquals(ssbos, plan.ssboCount(), passId + " ssboCount");
        assertEquals(samplers, plan.samplerCount(), passId + " samplerCount");
        assertEquals(images, plan.storageImageCount(), passId + " storageImageCount");
        assertEquals(pushBytes, plan.pushConstantBytes(), passId + " pushConstantBytes");
        assertEquals(bindless, plan.usesBindlessSet1(), passId + " usesBindlessSet1");
    }
}
