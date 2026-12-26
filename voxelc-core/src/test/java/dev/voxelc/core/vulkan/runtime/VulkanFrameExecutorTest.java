package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.FramePassActivation;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * L0 determinism tests for {@link FrameResourceTableFiller} and {@link VulkanFrameExecutor}:
 * verifies World, Hand, and headless recording determinism, explicit {@code absent} handling for
 * inactive {@code VANILLA_SOLID_*}, and collapsed {@code FrameRecordContext}.
 */
class VulkanFrameExecutorTest {

    private static final class StubSlotSource implements FrameResourceTableFiller.SlotSource {
        @Override
        public long ringBufferHandle(EngineGraphResource res, boolean isHand) {
            return switch (res) {
                case U_FRAME -> isHand ? 0x2001L : 0x1001L;
                case U_SHADING -> isHand ? 0x2002L : 0x1002L;
                case U_SKY_CLOUD -> 0x1003L;
                case SECTION_ORDER -> 0x1004L;
                default -> 0L;
            };
        }

        @Override
        public long poolBufferHandle(ArenaPoolId pool) {
            return pool == ArenaPoolId.QUAD_DATA ? 0x3005L : 0L;
        }

        @Override
        public long fallbackStorageBufferHandle() {
            return 0x4009L;
        }

        @Override
        public VmaVulkanRuntime.GpuImage fallbackSampledImage() {
            return new VmaVulkanRuntime.GpuImage(
                    0x5000L,
                    0L,
                    0x5001L,
                    new long[] {0x5001L},
                    0x5002L,
                    VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    1,
                    1,
                    1);
        }
    }

    @Test
    void fillerPopulatesAllEngineSlotsDeterministicallyAcrossWorldAndHandSubFrames() {
        ViewportSizing sizing = ViewportSizing.compute(1280, 720, 4096, 4096);
        ViewportResourceSet vr = createPopulatedTestViewportResources(sizing);
        ComputeOutputTarget target =
                ComputeOutputTarget.internalFallback(
                        0x6000L,
                        0x6001L,
                        0x6002L,
                        0x6003L,
                        true,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        StubSlotSource source = new StubSlotSource();

        FrameDispatchRequest.ExternalTextures emptyExt =
                new FrameDispatchRequest.ExternalTextures(0L, 0L, 0L, 0L, 0x7000L);
        FrameDispatchRequest.VanillaSolidSeedInput activeSeed =
                new FrameDispatchRequest.VanillaSolidSeedInput(0x8001L, 0x8002L, 0x8003L);

        FrameResourceTable worldTableA = new FrameResourceTable(EngineGraphResource.COUNT);
        FrameResourceTable worldTableB = new FrameResourceTable(EngineGraphResource.COUNT);
        FrameResourceTableFiller.fill(
                worldTableA, source, vr, target, 0x9001L, 0x9100L, emptyExt, activeSeed, false);
        FrameResourceTableFiller.fill(
                worldTableB, source, vr, target, 0x9001L, 0x9100L, emptyExt, activeSeed, false);

        long allMask = FrameResourceTable.ALL_ENGINE_SLOTS_MASK;
        assertEquals(allMask, worldTableA.populatedMask());
        assertEquals(worldTableA.populatedMask(), worldTableB.populatedMask());
        assertEquals(0L, worldTableA.absentMask());
        assertEquals(0x1001L, worldTableA.bufferHandle(EngineGraphResource.U_FRAME.ordinal()));
        assertEquals(0x1002L, worldTableA.bufferHandle(EngineGraphResource.U_SHADING.ordinal()));
        assertEquals(0x3005L, worldTableA.bufferHandle(EngineGraphResource.QUADS.ordinal()));
        assertEquals(0x3005L, worldTableA.handle(EngineGraphResource.QUADS.ordinal()));
        // Unallocated arena pool uses fallbackStorageBuffer (not activeVisBuffer) for Set 0
        // binding, 0L for barriers.
        assertEquals(0x4009L, worldTableA.bufferHandle(EngineGraphResource.MATERIALS.ordinal()));
        assertEquals(0L, worldTableA.handle(EngineGraphResource.MATERIALS.ordinal()));
        // Missing external atlas/lightmap use fallback sampled image.
        assertEquals(0x5001L, worldTableA.imageView(EngineGraphResource.BLOCK_ATLAS.ordinal()));
        assertEquals(
                0x8001L, worldTableA.imageView(EngineGraphResource.VANILLA_SOLID_COLOR.ordinal()));

        // Hand sub-frame without VanillaSolidSeed binds isolated Hand rings and marks
        // VANILLA_SOLID_* absent.
        FrameResourceTable handTable = new FrameResourceTable(EngineGraphResource.COUNT);
        FrameResourceTableFiller.fill(
                handTable,
                source,
                vr,
                target,
                0x9002L,
                0x9200L,
                emptyExt,
                FrameDispatchRequest.VanillaSolidSeedInput.NONE,
                true);
        assertEquals(allMask, handTable.populatedMask());
        assertTrue(handTable.isAbsent(EngineGraphResource.VANILLA_SOLID_COLOR));
        assertTrue(handTable.isAbsent(EngineGraphResource.VANILLA_SOLID_DEPTH));
        assertFalse(handTable.isAbsent(EngineGraphResource.U_FRAME));
        assertEquals(0x2001L, handTable.bufferHandle(EngineGraphResource.U_FRAME.ordinal()));
        assertEquals(0x2002L, handTable.bufferHandle(EngineGraphResource.U_SHADING.ordinal()));
        // World sky/section rings remain bound in Set 0 during Hand.
        assertEquals(0x1003L, handTable.bufferHandle(EngineGraphResource.U_SKY_CLOUD.ordinal()));
        assertEquals(0x1004L, handTable.bufferHandle(EngineGraphResource.SECTION_ORDER.ordinal()));
    }

    @Test
    void headlessWorldAndHandExecutionProducesDeterministicPassSequence() {
        RenderGraphExecutor execA = new RenderGraphExecutor(1280, 720, false);
        RenderGraphExecutor execB = new RenderGraphExecutor(1280, 720, false);
        ComputeOutputTarget target =
                ComputeOutputTarget.internalFallback(
                        100L, 101L, 102L, 103L, true, ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        long worldMask =
                FramePassActivation.worldMask(DebugViewMode.SHADED, true, 2, false, false, false);
        long handMask = FramePassActivation.handMask(DebugViewMode.SHADED, 2);
        RenderGraphExecutor.ExecutionParams worldParams =
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED, 4, 2, 0, worldMask, true, target);
        RenderGraphExecutor.ExecutionParams handParams =
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED, 0, 2, 0, handMask, true, target);

        RecordingRenderGraphCommandSink sinkA = new RecordingRenderGraphCommandSink();
        RecordingRenderGraphCommandSink sinkB = new RecordingRenderGraphCommandSink();
        VulkanFrameExecutor.executeWorldWithSink(execA, worldParams, sinkA);
        VulkanFrameExecutor.executeHandWithSink(execA, handParams, sinkA);
        VulkanFrameExecutor.executeWorldWithSink(execB, worldParams, sinkB);
        VulkanFrameExecutor.executeHandWithSink(execB, handParams, sinkB);

        assertEquals(sinkA.executedPasses(), sinkB.executedPasses());
        assertEquals(sinkA.commands(), sinkB.commands());
        assertTrue(
                VulkanFrameExecutor.FrameRecordContext.class.getDeclaredFields().length <= 10,
                "FrameRecordContext must remain compact after collapsing handle fields into FrameResourceTable");
    }

    private static ViewportResourceSet createPopulatedTestViewportResources(ViewportSizing sizing) {
        VmaVulkanRuntime.GpuBuffer[] bufs =
                new VmaVulkanRuntime.GpuBuffer[EngineGraphResource.COUNT];
        VmaVulkanRuntime.GpuImage[] imgs = new VmaVulkanRuntime.GpuImage[EngineGraphResource.COUNT];
        for (EngineGraphResource res : EngineGraphResource.values()) {
            if (res.isViewportBuffer()) {
                bufs[res.ordinal()] =
                        new VmaVulkanRuntime.GpuBuffer(0x7000L + res.ordinal(), 0L, 1024L);
            }
        }
        imgs[EngineGraphResource.HIZ_PYRAMID.ordinal()] =
                new VmaVulkanRuntime.GpuImage(
                        0x8100L,
                        0L,
                        0x8101L,
                        new long[] {0x8110L, 0x8111L},
                        0x8120L,
                        VK10.VK_FORMAT_R32_SFLOAT,
                        1280,
                        720,
                        2);
        imgs[EngineGraphResource.CLOUD_LAYER.ordinal()] =
                new VmaVulkanRuntime.GpuImage(
                        0x8200L,
                        0L,
                        0x8201L,
                        new long[] {0x8201L},
                        0x8220L,
                        VK10.VK_FORMAT_R32G32_UINT,
                        1280,
                        720,
                        1);
        return ViewportResourceSet.empty(sizing).withViewportHandlesForTest(bufs, imgs);
    }
}
