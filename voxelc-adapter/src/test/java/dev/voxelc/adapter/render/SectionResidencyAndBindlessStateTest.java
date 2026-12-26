package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.adapter.world.SectionCompileHooks;
import org.junit.jupiter.api.Test;

/**
 * Unit tests verifying the Phase-0 extraction of {@link SectionResidencyCoordinator} and {@link
 * GpuBindlessMaterialState} from {@link GpuRenderSession}.
 */
final class SectionResidencyAndBindlessStateTest {

    @Test
    void sectionResidencyCoordinatorStartsUnreadyAndHandlesLifecycleSafely() {
        try (SectionResidencyCoordinator coordinator =
                new SectionResidencyCoordinator(new SectionCompileHooks())) {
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
        assertThrows(
                NoSuchFieldException.class, () -> GpuRenderSession.class.getDeclaredField("arena"));
        assertThrows(
                NoSuchFieldException.class,
                () -> GpuRenderSession.class.getDeclaredField("sectionSortOrder"));
        assertThrows(
                NoSuchFieldException.class,
                () -> GpuRenderSession.class.getDeclaredField("bindlessDescriptorSet"));
        assertThrows(
                NoSuchFieldException.class,
                () -> GpuRenderSession.class.getDeclaredField("tierAPoolManager"));

        try (GpuRenderSession session = new GpuRenderSession()) {
            assertFalse(session.isArenaReady());
            assertEquals(0, session.residentSections());
            assertEquals(0L, session.bindlessLayoutHandle());
            assertNotNull(session.registrySync());
            assertTrue(session.snapshotTierAColorPoolDimensions().isEmpty());
        }
    }

    @Test
    void sectionResidencyCoordinatorAndSessionExposeUnifiedHorizonControlSurface() {
        try (SectionResidencyCoordinator coordinator =
                new SectionResidencyCoordinator(new SectionCompileHooks())) {
            assertEquals(0, coordinator.horizonActiveNodeCount());
            assertEquals(0L, coordinator.sprintFovChurnCount());
            assertNotNull(coordinator.horizonController());
            assertNotNull(coordinator.horizonResidencyCache());
        }
        try (GpuRenderSession session = new GpuRenderSession()) {
            assertNotNull(session.lodPolicyTable());
            assertEquals(0, session.horizonActiveNodeCount());
            assertEquals(0L, session.sprintFovChurnCount());
            float[] radii = new float[5];
            session.copyBaselineRingRadiiBlocks(radii);
            assertTrue(radii[1] > 0.0f && radii[4] >= radii[1]);
        }
    }
}
