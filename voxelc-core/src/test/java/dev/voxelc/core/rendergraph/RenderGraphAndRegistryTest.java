package dev.voxelc.core.rendergraph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.RenderStageId;
import dev.voxelc.api.ShaderPackHookDescriptor;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.testutil.RecordingResourceAllocator;
import dev.voxelc.testutil.TestRenderPassBuilder;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

class RenderGraphAndRegistryTest {

    @Test
    void definesDeclarativeEngineGraphResourceCatalogWithSet0BindingsAndCustomColorTex() {
        assertEquals(41, EngineGraphResource.COUNT);
        assertEquals(20, EngineGraphResource.SET0_BINDING_COUNT);
        ViewportSizing sizing = ViewportSizing.compute(1920, 1080, 4096, 4096);
        assertEquals(2040L * 1024L * 8L, EngineGraphResource.VIS_BUFFER.computeByteSize(sizing));
        assertTrue(EngineGraphResource.HIZ_PYRAMID.mipmapped());
        assertTrue(EngineGraphResource.HIZ_PYRAMID.persistent());
        assertEquals(EngineGraphResource.U_FRAME, EngineGraphResource.bySet0Binding(0));
        assertEquals(EngineGraphResource.LIGHTMAP, EngineGraphResource.bySet0Binding(17));
        assertEquals(
                "custom_colortex0",
                EngineGraphResource.customColorTexSpec(0, VK10.VK_FORMAT_R8G8B8A8_UNORM).name());
        assertThrows(
                IllegalArgumentException.class,
                () -> EngineGraphResource.customColorTexSpec(8, VK10.VK_FORMAT_R8G8B8A8_UNORM));
    }

    @Test
    void clampsHiZMipCountForUltraWideAnd4KViewportsAndValidatesExecutionParams() {
        assertEquals(11, ViewportSizing.compute(1920, 1080, 4096, 4096).hiZMipCount());
        assertEquals(12, ViewportSizing.compute(2048, 1080, 4096, 4096).hiZMipCount());
        assertEquals(
                ViewportSizing.MAX_HIZ_MIP_COUNT,
                ViewportSizing.compute(4096, 2160, 4096, 4096).hiZMipCount());
        assertEquals(
                ViewportSizing.MAX_HIZ_MIP_COUNT,
                ViewportSizing.compute(5120, 1440, 4096, 4096).hiZMipCount());

        ComputeOutputTarget target =
                ComputeOutputTarget.externalDirect(
                        1L,
                        2L,
                        3L,
                        4L,
                        VK10.VK_IMAGE_LAYOUT_GENERAL,
                        VK10.VK_IMAGE_LAYOUT_GENERAL,
                        VK10.VK_IMAGE_LAYOUT_GENERAL,
                        VK10.VK_IMAGE_LAYOUT_GENERAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        long mask =
                FramePassActivation.worldMask(DebugViewMode.SHADED, false, 0, false, false, false);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new RenderGraphExecutor.ExecutionParams(
                                DebugViewMode.SHADED, -1, 0, 0, mask, false, target));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new RenderGraphExecutor.ExecutionParams(
                                DebugViewMode.SHADED, 0, -1, 0, mask, false, target));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new RenderGraphExecutor.ExecutionParams(
                                DebugViewMode.SHADED, 0, 0, -1, mask, false, target));
    }

    @Test
    void dispatchRuleVariantsComputeExpectedDimensions() {
        assertEquals(
                new DispatchRule.WorkgroupDimensions(240, 135, 1),
                DispatchRule.FullScreen8x8.INSTANCE.resolve(1920, 1080));
        assertEquals(
                new DispatchRule.WorkgroupDimensions(120, 68, 1),
                DispatchRule.HalfScreen8x8.INSTANCE.resolve(1920, 1080));
        assertEquals(
                new DispatchRule.WorkgroupDimensions(60, 34, 1),
                DispatchRule.Tile32.INSTANCE.resolve(1920, 1080));
        assertEquals(new DispatchRule.Indirect(2).indirectSlotIndex(), 2);
        assertEquals(
                new DispatchRule.WorkgroupDimensions(4, 2, 1),
                new DispatchRule.Custom(4, 2, 1).toDimensions());
        assertEquals(
                HookPoint.BEFORE, HookPoint.fromApi(ShaderPackHookDescriptor.HookPoint.BEFORE));
        assertEquals(
                HookPoint.REPLACE, HookPoint.fromApi(ShaderPackHookDescriptor.HookPoint.REPLACE));
        assertEquals(HookPoint.AFTER, HookPoint.fromApi(ShaderPackHookDescriptor.HookPoint.AFTER));
    }

    @Test
    void resolvesBeforeReplaceAfterOrderingAndTieBreaksDeterministically() {
        RenderGraph graph =
                new RenderGraph()
                        .addPass(
                                TestRenderPassBuilder.pass("default_lighting")
                                        .stage(RenderStageId.DEFERRED_LIGHTING)
                                        .hook(HookPoint.REPLACE)
                                        .priority(0)
                                        .defaultPass(true)
                                        .sideEffect(true)
                                        .build())
                        .addPass(
                                TestRenderPassBuilder.pass("before_b")
                                        .stage(RenderStageId.DEFERRED_LIGHTING)
                                        .hook(HookPoint.BEFORE)
                                        .priority(10)
                                        .shaderPackPass()
                                        .sideEffect(true)
                                        .build())
                        .addPass(
                                TestRenderPassBuilder.pass("before_a")
                                        .stage(RenderStageId.DEFERRED_LIGHTING)
                                        .hook(HookPoint.BEFORE)
                                        .priority(10)
                                        .shaderPackPass()
                                        .sideEffect(true)
                                        .build())
                        .addPass(
                                TestRenderPassBuilder.pass("before_first")
                                        .stage(RenderStageId.DEFERRED_LIGHTING)
                                        .hook(HookPoint.BEFORE)
                                        .priority(-5)
                                        .shaderPackPass()
                                        .sideEffect(true)
                                        .build())
                        .addPass(
                                TestRenderPassBuilder.pass("replace_low")
                                        .stage(RenderStageId.DEFERRED_LIGHTING)
                                        .hook(HookPoint.REPLACE)
                                        .priority(5)
                                        .shaderPackPass()
                                        .sideEffect(true)
                                        .build())
                        .addPass(
                                TestRenderPassBuilder.pass("replace_high_b")
                                        .stage(RenderStageId.DEFERRED_LIGHTING)
                                        .hook(HookPoint.REPLACE)
                                        .priority(20)
                                        .shaderPackPass()
                                        .sideEffect(true)
                                        .build())
                        .addPass(
                                TestRenderPassBuilder.pass("replace_high_a")
                                        .stage(RenderStageId.DEFERRED_LIGHTING)
                                        .hook(HookPoint.REPLACE)
                                        .priority(20)
                                        .shaderPackPass()
                                        .sideEffect(true)
                                        .build())
                        .addPass(
                                TestRenderPassBuilder.pass("after_b")
                                        .stage(RenderStageId.DEFERRED_LIGHTING)
                                        .hook(HookPoint.AFTER)
                                        .priority(1)
                                        .shaderPackPass()
                                        .sideEffect(true)
                                        .build())
                        .addPass(
                                TestRenderPassBuilder.pass("after_a")
                                        .stage(RenderStageId.DEFERRED_LIGHTING)
                                        .hook(HookPoint.AFTER)
                                        .priority(1)
                                        .shaderPackPass()
                                        .sideEffect(true)
                                        .build());

        RenderGraph.CompiledRenderGraph compiled = graph.compile(1280, 720);
        List<String> ids = compiled.livePasses().stream().map(RenderPassSpec::id).toList();
        assertEquals(
                List.of(
                        "before_first",
                        "before_a",
                        "before_b",
                        "replace_high_a",
                        "after_a",
                        "after_b"),
                ids);
    }

    @Test
    void rejectsDuplicatePassIds() {
        RenderGraph graph =
                new RenderGraph()
                        .addPass(
                                TestRenderPassBuilder.pass("dup_id")
                                        .stage(RenderStageId.PREPARE)
                                        .sideEffect(true)
                                        .build());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        graph.addPass(
                                TestRenderPassBuilder.pass("dup_id")
                                        .stage(RenderStageId.POST_PROCESS)
                                        .build()));
    }

    @Test
    void backwardPruningDropsDeadPassesAndKeepsAllReadsAndWritesOfLivePasses() {
        RenderGraph graph =
                new RenderGraph()
                        .addPass(
                                TestRenderPassBuilder.pass("dead_gbuffer")
                                        .stage(RenderStageId.GBUFFER_RESOLVE)
                                        .writesStorage("custom_colortex1")
                                        .build())
                        .addPass(
                                TestRenderPassBuilder.pass("live_vbuffer")
                                        .stage(RenderStageId.LARRABEE_VBUFFER)
                                        .readsSampled(EngineGraphResource.HIZ_PYRAMID)
                                        .writesStorage(EngineGraphResource.VIS_BUFFER)
                                        .writesStorage(
                                                "custom_colortex0") // unread write by a live pass
                                        .build())
                        .addPass(
                                TestRenderPassBuilder.pass("present")
                                        .stage(RenderStageId.PRESENT_RESOLVE)
                                        .readsStorage(EngineGraphResource.VIS_BUFFER)
                                        .writesStorage(EngineGraphResource.OUT_COLOR)
                                        .sideEffect(true)
                                        .build());

        RenderGraph.CompiledRenderGraph compiled = graph.compile(1280, 720);
        assertEquals(
                List.of("live_vbuffer", "present"),
                compiled.livePasses().stream().map(RenderPassSpec::id).toList());
        assertTrue(compiled.prunedPassIds().contains("dead_gbuffer"));
        // Allocation invariant (Spec 3.5): liveResources includes ALL reads and writes of live
        // passes
        assertTrue(compiled.liveResources().contains("hiz_pyramid"));
        assertTrue(compiled.liveResources().contains("vis_buffer"));
        assertTrue(compiled.liveResources().contains("custom_colortex0"));
        assertTrue(compiled.liveResources().contains("uOutColor"));
        assertFalse(compiled.liveResources().contains("custom_colortex1"));
    }

    @Test
    void registryReallocatesOnFormatOverrideOrResizeAndReusesUnchangedHandles() {
        RecordingResourceAllocator allocator = new RecordingResourceAllocator();
        try (RenderResourceRegistry registry = new RenderResourceRegistry(allocator)) {
            RenderGraph graphA =
                    new RenderGraph()
                            .addPass(
                                    TestRenderPassBuilder.pass("post")
                                            .stage(RenderStageId.POST_PROCESS)
                                            .writesStorage("custom_colortex0")
                                            .writesStorage(EngineGraphResource.OUT_COLOR)
                                            .sideEffect(true)
                                            .build());

            RenderGraph.CompiledRenderGraph compiledA = graphA.compile(1280, 720);
            assertTrue(registry.sync(compiledA, 1280, 720));
            long initialCustomHandle = registry.get("custom_colortex0").orElseThrow().handle();
            long initialSceneHandle = registry.get("uOutColor").orElseThrow().handle();

            // Syncing identical graph & viewport should reuse handles (0 new allocations).
            assertFalse(registry.sync(compiledA, 1280, 720));
            assertEquals(
                    initialCustomHandle, registry.get("custom_colortex0").orElseThrow().handle());

            // Spec 5.2.3 regression: Shader Pack format override on custom_colortex0 MUST
            // reallocate!
            RenderGraph graphB =
                    new RenderGraph()
                            .registerResourceSpec(
                                    EngineGraphResource.customColorTexSpec(
                                            0, VK10.VK_FORMAT_R8G8B8A8_UNORM))
                            .addPass(
                                    TestRenderPassBuilder.pass("post")
                                            .stage(RenderStageId.POST_PROCESS)
                                            .writesStorage("custom_colortex0")
                                            .writesStorage(EngineGraphResource.OUT_COLOR)
                                            .sideEffect(true)
                                            .build());

            assertTrue(registry.sync(graphB.compile(1280, 720), 1280, 720));
            assertNotEquals(
                    initialCustomHandle, registry.get("custom_colortex0").orElseThrow().handle());
            assertEquals(initialSceneHandle, registry.get("uOutColor").orElseThrow().handle());
            assertEquals(2L, allocator.allocationCountFor("custom_colortex0"));
            assertEquals(1L, allocator.destructionCountFor("custom_colortex0"));
            assertEquals(1L, allocator.allocationCountFor("uOutColor"));

            // Viewport resize reallocates both.
            assertTrue(registry.sync(graphB.compile(1920, 1080), 1920, 1080));
            assertEquals(3L, allocator.allocationCountFor("custom_colortex0"));
            assertEquals(2L, allocator.allocationCountFor("uOutColor"));
        }
    }

    @Test
    void registryDefersDestructionForThreeFramesBeforeReleasing() {
        RecordingResourceAllocator allocator = new RecordingResourceAllocator();
        try (RenderResourceRegistry registry = new RenderResourceRegistry(allocator, 3)) {
            RenderGraph graph =
                    new RenderGraph()
                            .addPass(
                                    TestRenderPassBuilder.pass("post")
                                            .stage(RenderStageId.POST_PROCESS)
                                            .writesStorage("custom_colortex0")
                                            .sideEffect(true)
                                            .build());
            assertTrue(registry.sync(graph.compile(1280, 720), 1280, 720, 10L));
            assertTrue(registry.sync(graph.compile(1920, 1080), 1920, 1080, 11L));
            assertEquals(0L, allocator.destructionCountFor("custom_colortex0"));

            assertFalse(registry.sync(graph.compile(1920, 1080), 1920, 1080, 13L));
            assertEquals(0L, allocator.destructionCountFor("custom_colortex0"));

            assertFalse(registry.sync(graph.compile(1920, 1080), 1920, 1080, 14L));
            assertEquals(1L, allocator.destructionCountFor("custom_colortex0"));
        }
        assertEquals(2L, allocator.destructionCountFor("custom_colortex0"));
    }
}
