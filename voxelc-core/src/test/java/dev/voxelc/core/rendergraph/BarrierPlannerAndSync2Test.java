package dev.voxelc.core.rendergraph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.RenderStageId;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import dev.voxelc.testutil.RecordingResourceAllocator;
import dev.voxelc.testutil.TestRenderPassBuilder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkBufferMemoryBarrier2;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;

class BarrierPlannerAndSync2Test {

    @Test
    void coalescesIntraPassDuplicateResourceIntoReadWriteStorage() {
        RenderPassSpec pass =
                TestRenderPassBuilder.pass("read_and_write_same_res")
                        .stage(RenderStageId.LARRABEE_VBUFFER)
                        .readsStorage(EngineGraphResource.VIS_BUFFER)
                        .writesStorage(EngineGraphResource.VIS_BUFFER)
                        .sideEffect(true)
                        .build();

        Map<String, ResourceAccessMode> coalesced =
                BarrierPlanner.coalescePassUsages(pass.usages());
        assertEquals(1, coalesced.size());
        assertEquals(ResourceAccessMode.READ_WRITE_STORAGE, coalesced.get("vis_buffer"));

        RenderGraph.CompiledRenderGraph compiled =
                new RenderGraph().addPass(pass).compile(1280, 720);
        BarrierPlanner.DualBarrierPlans plans = compiled.planStaticBarriers();

        // Single pass cold start on a buffer needs 0 barriers (no duplicate intra-pass barrier!).
        assertEquals(
                0, plans.initialPlan().batchForPass("read_and_write_same_res").totalBarrierCount());
        // Steady-state Frame 1+ emits exactly 1 cross-frame WAW/RAW/WAR barrier for vis_buffer.
        assertEquals(
                1,
                plans.steadyStatePlan()
                        .batchForPass("read_and_write_same_res")
                        .bufferBarriers()
                        .size());
    }

    @Test
    void emitsZeroBarriersOnSameLayoutReadAfterRead() {
        RenderGraph graph =
                new RenderGraph()
                        .addPass(
                                TestRenderPassBuilder.pass("write_scene")
                                        .stage(RenderStageId.LARRABEE_VBUFFER)
                                        .writesStorage(EngineGraphResource.OUT_COLOR)
                                        .writesStorage(EngineGraphResource.VIS_BUFFER)
                                        .build())
                        .addPass(
                                TestRenderPassBuilder.pass("reader_1")
                                        .stage(RenderStageId.DEFERRED_LIGHTING)
                                        .readsSampled(EngineGraphResource.OUT_COLOR)
                                        .readsStorage(EngineGraphResource.VIS_BUFFER)
                                        .sideEffect(true)
                                        .build())
                        .addPass(
                                TestRenderPassBuilder.pass("reader_2")
                                        .stage(RenderStageId.POST_PROCESS)
                                        .readsSampled(EngineGraphResource.OUT_COLOR)
                                        .readsStorage(EngineGraphResource.VIS_BUFFER)
                                        .sideEffect(true)
                                        .build());

        BarrierPlanner.DualBarrierPlans plans = graph.compile(1280, 720).planStaticBarriers();
        // reader_1 transitions uOutColor GENERAL -> SHADER_READ_ONLY_OPTIMAL + RAW on vis_buffer.
        BarrierBatch r1 = plans.initialPlan().batchForPass("reader_1");
        assertEquals(1, r1.bufferBarriers().size());
        assertEquals(1, r1.imageBarriers().size());

        // reader_2 performs same-layout RAR on uOutColor and RAR on vis_buffer -> 0 barriers!
        BarrierBatch r2 = plans.initialPlan().batchForPass("reader_2");
        assertTrue(r2.isEmpty());
        assertTrue(plans.steadyStatePlan().batchForPass("reader_2").isEmpty());
    }

    @Test
    void dualPlansPreservePersistentHiZPyramidAcrossFrames() {
        RenderGraph graph =
                new RenderGraph()
                        .addPass(
                                TestRenderPassBuilder.pass("cull_read_prev_hiz")
                                        .stage(RenderStageId.GEOMETRY_SETUP_BIN)
                                        .readsSampled(EngineGraphResource.HIZ_PYRAMID)
                                        .writesStorage(EngineGraphResource.VIS_BUFFER)
                                        .build())
                        .addPass(
                                TestRenderPassBuilder.pass("build_current_hiz")
                                        .stage(RenderStageId.LARRABEE_VBUFFER)
                                        .readsStorage(EngineGraphResource.VIS_BUFFER)
                                        .writesStorage(EngineGraphResource.HIZ_PYRAMID)
                                        .sideEffect(true)
                                        .build());

        BarrierPlanner.DualBarrierPlans plans = graph.compile(1920, 1080).planStaticBarriers();

        // Initial plan (Frame 0): hiz_pyramid transitions from UNDEFINED ->
        // SHADER_READ_ONLY_OPTIMAL.
        BarrierBatch.ImageBarrier initHiZ =
                plans.initialPlan().batchForPass("cull_read_prev_hiz").imageBarriers().getFirst();
        assertEquals("hiz_pyramid", initHiZ.resourceName());
        assertEquals(VK10.VK_IMAGE_LAYOUT_UNDEFINED, initHiZ.oldLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, initHiZ.newLayout());
        assertTrue(initHiZ.mipmapped());

        // Steady-state plan (Frame 1+): hiz_pyramid preserves end-of-Frame-0 GENERAL layout!
        BarrierBatch.ImageBarrier steadyHiZ =
                plans.steadyStatePlan()
                        .batchForPass("cull_read_prev_hiz")
                        .imageBarriers()
                        .getFirst();
        assertEquals("hiz_pyramid", steadyHiZ.resourceName());
        assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, steadyHiZ.oldLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, steadyHiZ.newLayout());
    }

    @Test
    void sync2BarrierEmitterPopulatesVkDependencyInfoStructs() {
        RenderGraph graph =
                new RenderGraph()
                        .addPass(
                                TestRenderPassBuilder.pass("write_all")
                                        .stage(RenderStageId.LARRABEE_VBUFFER)
                                        .writesStorage(EngineGraphResource.VIS_BUFFER)
                                        .writesStorage(EngineGraphResource.HIZ_PYRAMID)
                                        .build())
                        .addPass(
                                TestRenderPassBuilder.pass("read_all")
                                        .stage(RenderStageId.POST_PROCESS)
                                        .readsStorage(EngineGraphResource.VIS_BUFFER)
                                        .readsSampled(EngineGraphResource.HIZ_PYRAMID)
                                        .sideEffect(true)
                                        .build());

        RenderGraph.CompiledRenderGraph compiled = graph.compile(1280, 720);
        BarrierPlanner.DualBarrierPlans plans = compiled.planStaticBarriers();
        RecordingResourceAllocator allocator = new RecordingResourceAllocator();
        try (RenderResourceRegistry registry = new RenderResourceRegistry(allocator)) {
            registry.sync(compiled, 1280, 720);

            List<Integer> emittedBufCounts = new ArrayList<>();
            List<Integer> emittedImgCounts = new ArrayList<>();
            List<Integer> emittedImgMipCounts = new ArrayList<>();
            List<Long> emittedBufHandles = new ArrayList<>();

            Sync2BarrierEmitter emitter =
                    new Sync2BarrierEmitter((_, depInfo) -> {
                        assertEquals(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO, depInfo.sType());
                        emittedBufCounts.add(depInfo.bufferMemoryBarrierCount());
                        emittedImgCounts.add(depInfo.imageMemoryBarrierCount());
                        VkBufferMemoryBarrier2.Buffer bufs = depInfo.pBufferMemoryBarriers();
                        if (bufs != null && bufs.capacity() > 0) {
                            emittedBufHandles.add(bufs.get(0).buffer());
                        }
                        VkImageMemoryBarrier2.Buffer imgs = depInfo.pImageMemoryBarriers();
                        if (imgs != null && imgs.capacity() > 0) {
                            emittedImgMipCounts.add(imgs.get(0).subresourceRange().levelCount());
                        }
                    });

            BarrierBatch readBatch = plans.initialPlan().batchForPass("read_all");
            assertTrue(emitter.emit(null, readBatch, registry.asHandleResolver()));
            assertEquals(List.of(1), emittedBufCounts);
            assertEquals(List.of(1), emittedImgCounts);
            assertEquals(
                    List.of(registry.get("vis_buffer").orElseThrow().handle()), emittedBufHandles);
            assertEquals(
                    List.of(registry.get("hiz_pyramid").orElseThrow().mipLevels()),
                    emittedImgMipCounts);

            // Empty batch emits nothing.
            assertFalse(
                    emitter.emit(
                            null,
                            new BarrierBatch("noop", List.of(), List.of()),
                            registry.asHandleResolver()));
        }
    }
}
