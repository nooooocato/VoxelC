package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * GPU-free contract and state-machine tests for {@link EngineGlobalDescriptorSet}: Set 0 binding
 * specification, per-slot dirty tracking, world-vs-hand slot isolation, partial-init cleanup, and
 * {@link EngineGlobalDescriptorSet#close()} guards.
 */
final class EngineGlobalDescriptorSetTest {

    private record UpdateCall(long dstSet, long dirtyMask, int dirtyBufCount, int dirtyImgCount) {}

    private static final class RecordingOps implements EngineGlobalDescriptorSet.DescriptorOps {
        final List<UpdateCall> updates = new ArrayList<>();
        final List<Long> boundSets = new ArrayList<>();
        int destroyCalls;
        long lastDestroyedPool;
        long lastDestroyedLayout;
        boolean failAllocate;

        @Override
        public long createLayout() {
            return 0x100L;
        }

        @Override
        public long createPool() {
            return 0x200L;
        }

        @Override
        public long[] allocateSets(long pool, long layout) {
            if (failAllocate) {
                throw new IllegalStateException("simulated allocate failure");
            }
            return new long[] {0x1000L, 0x1001L, 0x1002L, 0x2000L, 0x2001L, 0x2002L};
        }

        @Override
        public void updateDescriptors(
                long dstSet,
                long dirtyMask,
                int dirtyBufCount,
                int dirtyImgCount,
                long[] handles,
                long[] samplers,
                int[] layouts) {
            updates.add(new UpdateCall(dstSet, dirtyMask, dirtyBufCount, dirtyImgCount));
        }

        @Override
        public void bindSet0(VkCommandBuffer cmd, long pipelineLayout, long set0) {
            boundSets.add(set0);
        }

        @Override
        public void destroy(long pool, long layout) {
            destroyCalls++;
            lastDestroyedPool = pool;
            lastDestroyedLayout = layout;
        }
    }

    @Test
    void describeBindingsMatchesFixedEighteenBindingSet0Contract() {
        List<EngineGlobalDescriptorSet.BindingSpec> specs =
                EngineGlobalDescriptorSet.describeBindings();
        assertEquals(EngineGlobalDescriptorSet.BINDING_COUNT, specs.size());
        for (int i = 0; i < specs.size(); i++) {
            EngineGlobalDescriptorSet.BindingSpec spec = specs.get(i);
            assertEquals(i, spec.binding());
            assertEquals(EngineGraphResource.bySet0Binding(i), spec.resource());
            assertEquals(VK10.VK_SHADER_STAGE_COMPUTE_BIT, spec.stageFlags());
            int expectedType =
                    i <= 2
                            ? VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                            : (i < 16
                                    ? VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                                    : VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
            assertEquals(expectedType, spec.descriptorType());
        }
    }

    @Test
    void dirtyTrackingSkipsSteadyStateUpdatesAndIsolatesWorldVsHandSlots() {
        RecordingOps ops = new RecordingOps();
        long[] worldHandles = sampleHandles(100L);
        long[] worldSamplers = sampleSamplers(500L);
        int[] worldLayouts = sampleLayouts(VK10.VK_IMAGE_LAYOUT_GENERAL);

        long[] handHandles = sampleHandles(300L);
        long[] handSamplers = sampleSamplers(700L);
        int[] handLayouts = sampleLayouts(VK10.VK_IMAGE_LAYOUT_GENERAL);

        try (EngineGlobalDescriptorSet set = new EngineGlobalDescriptorSet(ops)) {
            long all18Mask = (1L << EngineGlobalDescriptorSet.BINDING_COUNT) - 1L;

            // Initial bind on world slot 0 marks all 20 bindings dirty (16 buffers + 4 sampled
            // images).
            long mask0 =
                    set.applyDirtyTrackingAndBind(
                            null, 0x55L, 0, false, worldHandles, worldSamplers, worldLayouts);
            assertEquals(all18Mask, mask0);
            assertEquals(1, ops.updates.size());
            assertEquals(new UpdateCall(0x1000L, all18Mask, 16, 4), ops.updates.getLast());
            assertEquals(0x1000L, ops.boundSets.getLast());

            // Steady-state repeat on world slot 0 performs zero descriptor updates but still binds
            // Set 0.
            long maskSteady =
                    set.applyDirtyTrackingAndBind(
                            null, 0x55L, 0, false, worldHandles, worldSamplers, worldLayouts);
            assertEquals(0L, maskSteady);
            assertEquals(1, ops.updates.size());
            assertEquals(2, ops.boundSets.size());

            // Hand slot 0 maps to isolated set index 3 (0x2000L) without polluting world slot 0.
            long handMask =
                    set.applyDirtyTrackingAndBind(
                            null, 0x55L, 0, true, handHandles, handSamplers, handLayouts);
            assertEquals(all18Mask, handMask);
            assertEquals(0x2000L, ops.boundSets.getLast());
            assertEquals(2, ops.updates.size());

            // Re-binding world slot 0 (with wrapped slot index 3) remains clean.
            assertEquals(
                    0L,
                    set.applyDirtyTrackingAndBind(
                            null, 0x55L, 3, false, worldHandles, worldSamplers, worldLayouts));
            assertEquals(0x1000L, ops.boundSets.getLast());
            assertEquals(2, ops.updates.size());

            // Mutating only binding 16 (BLOCK_ATLAS) dirties strictly bit 16 (0 buffers, 1 image).
            worldHandles[16] = 9999L;
            long atlasMask =
                    set.applyDirtyTrackingAndBind(
                            null, 0x55L, 0, false, worldHandles, worldSamplers, worldLayouts);
            assertEquals(1L << 16, atlasMask);
            assertEquals(new UpdateCall(0x1000L, 1L << 16, 0, 1), ops.updates.getLast());

            // Mutating only binding 4 (DYNAMIC_GENERAL_QUADS) on hand slot 0 dirties strictly bit
            // 4.
            handHandles[4] = 8888L;
            long dynMask =
                    set.applyDirtyTrackingAndBind(
                            null, 0x55L, 0, true, handHandles, handSamplers, handLayouts);
            assertEquals(1L << 4, dynMask);
            assertEquals(new UpdateCall(0x2000L, 1L << 4, 1, 0), ops.updates.getLast());
        }
    }

    @Test
    void dirtyTrackingSupportsBitPositionsAtAndAbove31WithoutWrapAround() {
        RecordingOps ops = new RecordingOps();
        int wideBindings = 40;
        long[] handles = new long[wideBindings];
        long[] samplers = new long[wideBindings];
        int[] layouts = new int[wideBindings];
        for (int i = 0; i < wideBindings; i++) {
            handles[i] = 1000L + i;
        }
        samplers[16] = 2000L;
        samplers[17] = 2001L;
        layouts[16] = VK10.VK_IMAGE_LAYOUT_GENERAL;
        layouts[17] = VK10.VK_IMAGE_LAYOUT_GENERAL;

        try (EngineGlobalDescriptorSet set = new EngineGlobalDescriptorSet(ops, wideBindings)) {
            long initialMask =
                    set.applyDirtyTrackingAndBind(
                            null, 0x55L, 0, false, handles, samplers, layouts);
            assertEquals((1L << wideBindings) - 1L, initialMask);

            handles[31] = 9931L;
            handles[32] = 9932L;
            handles[39] = 9939L;
            long highMask =
                    set.applyDirtyTrackingAndBind(
                            null, 0x55L, 0, false, handles, samplers, layouts);
            long expectedHighMask = (1L << 31) | (1L << 32) | (1L << 39);
            assertEquals(expectedHighMask, highMask);
            assertEquals(new UpdateCall(0x1000L, expectedHighMask, 3, 0), ops.updates.getLast());
        }
    }

    @Test
    void enforcesCloseGuardIdempotencyAndCleansUpOnPartialInitFailure() {
        RecordingOps ops = new RecordingOps();
        EngineGlobalDescriptorSet set = new EngineGlobalDescriptorSet(ops);
        assertEquals(0x100L, set.descriptorSetLayout());

        set.close();
        set.close();
        assertEquals(1, ops.destroyCalls);
        assertEquals(0x200L, ops.lastDestroyedPool);
        assertEquals(0x100L, ops.lastDestroyedLayout);

        long[] handles = sampleHandles(10L);
        long[] samplers = sampleSamplers(20L);
        int[] layouts = sampleLayouts(VK10.VK_IMAGE_LAYOUT_GENERAL);
        assertThrows(IllegalStateException.class, set::descriptorSetLayout);
        assertThrows(
                IllegalStateException.class,
                () ->
                        set.applyDirtyTrackingAndBind(
                                null, 0x55L, 0, false, handles, samplers, layouts));

        RecordingOps failingOps = new RecordingOps();
        failingOps.failAllocate = true;
        assertThrows(IllegalStateException.class, () -> new EngineGlobalDescriptorSet(failingOps));
        assertEquals(1, failingOps.destroyCalls);
        assertEquals(0x200L, failingOps.lastDestroyedPool);
        assertEquals(0x100L, failingOps.lastDestroyedLayout);
    }

    private static long[] sampleHandles(long base) {
        long[] handles = new long[EngineGlobalDescriptorSet.BINDING_COUNT];
        for (int i = 0; i < handles.length; i++) {
            handles[i] = base + i;
        }
        return handles;
    }

    private static long[] sampleSamplers(long base) {
        long[] samplers = new long[EngineGlobalDescriptorSet.BINDING_COUNT];
        samplers[16] = base;
        samplers[17] = base + 1;
        return samplers;
    }

    private static int[] sampleLayouts(int imageLayout) {
        int[] layouts = new int[EngineGlobalDescriptorSet.BINDING_COUNT];
        layouts[16] = imageLayout;
        layouts[17] = imageLayout;
        return layouts;
    }
}
