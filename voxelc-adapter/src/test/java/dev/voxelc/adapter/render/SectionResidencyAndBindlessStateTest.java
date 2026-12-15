package dev.voxelc.adapter.render;

import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.adapter.world.SectionCompileHooks;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests verifying the Phase-0 extraction of {@link SectionResidencyCoordinator} and
 * {@link GpuBindlessMaterialState} from {@link GpuRenderSession}.
 */
final class SectionResidencyAndBindlessStateTest {

    @Test
    void sectionResidencyCoordinatorStartsUnreadyAndHandlesLifecycleSafely() {
        try (SectionResidencyCoordinator coordinator = new SectionResidencyCoordinator(new SectionCompileHooks())) {
            assertFalse(coordinator.isReady());
            assertEquals(0, coordinator.residentSections());
            assertEquals(0, coordinator.allocatedQuadSlots());
            assertEquals(0, coordinator.lastDispatchedSectionSlots());
            assertEquals(-1, coordinator.findResidentSectionSlot(0, 0, 0));
            assertNull(coordinator.residentSectionAtSlot(0));
            assertFalse(coordinator.hasActiveStaticGeneralQuads());

            // Safe no-ops before GPU arena initialization
            coordinator.evictChunkColumn(2, -3);
            coordinator.resetWorld();
            assertEquals(0, coordinator.residentSections());
        }
    }

    @Test
    void gpuBindlessMaterialStateStartsCleanlyWithoutVulkanDevice() {
        try (GpuBindlessMaterialState state =
                     new GpuBindlessMaterialState(ResourcePackAssetContext.createDefault())) {
            assertNotNull(state.registrySync());
            assertEquals(0L, state.bindlessLayoutHandle());
            assertEquals(0L, state.dynamicBufferHandle());
            assertEquals(0L, state.bindlessSetHandleForFrame(0L));
            assertEquals(0L, state.syncBindlessForFrame(0L));
            assertTrue(state.snapshotTierAColorPoolDimensions().isEmpty());
            assertEquals(0, state.prepareWorldFrameDynamicQuads(1L));
            state.invalidateUploadedMaterialVersion();
        }
    }

    @Test
    void gpuRenderSessionDelegatesResidencyAndBindlessWithoutDuplicateFields() {
        assertThrows(NoSuchFieldException.class, () -> GpuRenderSession.class.getDeclaredField("arena"));
        assertThrows(NoSuchFieldException.class, () -> GpuRenderSession.class.getDeclaredField("sectionSortOrder"));
        assertThrows(NoSuchFieldException.class, () -> GpuRenderSession.class.getDeclaredField("bindlessDescriptorSet"));
        assertThrows(NoSuchFieldException.class, () -> GpuRenderSession.class.getDeclaredField("tierAPoolManager"));

        try (GpuRenderSession session = new GpuRenderSession()) {
            assertFalse(session.isArenaReady());
            assertEquals(0, session.residentSections());
            assertEquals(0L, session.bindlessLayoutHandle());
            assertNotNull(session.registrySync());
            assertTrue(session.snapshotTierAColorPoolDimensions().isEmpty());
        }
    }

    @Test
    void horizonStagingWatermarkExceedsLod0WatermarkAndPreservesFastFlightHeadroom() {
        assertTrue(SectionResidencyCoordinator.HORIZON_STAGING_WATERMARK_RATIO
                        > SectionUploadController.DEFAULT_STAGING_WATERMARK_RATIO,
                "Horizon staging watermark must strictly exceed LOD 0 upload watermark so fast flight never zeroes horizon budget");
        long slabCap = 8L << 20;
        long lod0AtWatermark = (long) (slabCap * SectionUploadController.DEFAULT_STAGING_WATERMARK_RATIO);
        long horizonBudget = SectionResidencyCoordinator.computeHorizonStagingBudgetBytes(slabCap, lod0AtWatermark);
        assertTrue(horizonBudget >= (1L << 20),
                "Expected >= 1 MiB reserved horizon staging headroom when LOD 0 reaches 75% watermark, got " + horizonBudget);
        assertEquals(0L, SectionResidencyCoordinator.computeHorizonStagingBudgetBytes(slabCap, slabCap));

        // Adaptive watermark helper preserves closed-loop reserved headroom and caps at 4 MiB.
        long adaptiveHorizonWatermark = (long) (slabCap * 0.86);
        long adaptiveLod0Watermark = (long) (slabCap * 0.56);
        long adaptiveBudget = SectionResidencyCoordinator.computeHorizonStagingBudgetFromWatermark(
                adaptiveHorizonWatermark, adaptiveLod0Watermark);
        assertEquals(adaptiveHorizonWatermark - adaptiveLod0Watermark, adaptiveBudget);
        assertEquals(0L, SectionResidencyCoordinator.computeHorizonStagingBudgetFromWatermark(
                adaptiveHorizonWatermark, adaptiveHorizonWatermark + 64L));
    }
}
