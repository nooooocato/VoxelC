package dev.voxelc.core.rendergraph;

import dev.voxelc.api.RenderStageId;
import dev.voxelc.api.ShaderPackHookDescriptor;
import dev.voxelc.testutil.RecordingResourceAllocator;
import dev.voxelc.testutil.TestRenderPassBuilder;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RenderGraphAndRegistryTest {

    @Test
    void definesAll17CanonicalResourcesWithSpecFormulas() {
        assertEquals(17, CanonicalResource.values().length);
        assertEquals(17, CanonicalResource.allByName().size());
        assertEquals(2040L * 1024L * 8L, CanonicalResource.VIS_BUFFER.computeByteSize(1920, 1080));
        assertEquals(60L * 34L * 64L * 4L, CanonicalResource.TILE_LIGHT_LIST.computeByteSize(1920, 1080));
        assertTrue(CanonicalResource.HIZ_PYRAMID.mipmapped());
        assertTrue(CanonicalResource.HIZ_PYRAMID.persistent());
        assertTrue(CanonicalResource.CUSTOM_COLORTEX0.formatOverridable());
        assertTrue(CanonicalResource.CUSTOM_COLORTEX7.formatOverridable());
        assertFalse(CanonicalResource.SCENE_COLOR.formatOverridable());
        assertThrows(IllegalArgumentException.class, () ->
                CanonicalResource.SCENE_COLOR.toSpecWithFormat(1280, 720, VK10.VK_FORMAT_R8G8B8A8_UNORM)
        );
    }

    @Test
    void dispatchRuleVariantsComputeExpectedDimensions() {
        assertEquals(
                new DispatchRule.WorkgroupDimensions(240, 135, 1),
                DispatchRule.FullScreen8x8.INSTANCE.resolve(1920, 1080)
        );
        assertEquals(
                new DispatchRule.WorkgroupDimensions(120, 68, 1),
                DispatchRule.HalfScreen8x8.INSTANCE.resolve(1920, 1080)
        );
        assertEquals(
                new DispatchRule.WorkgroupDimensions(60, 34, 1),
                DispatchRule.Tile32.INSTANCE.resolve(1920, 1080)
        );
        assertEquals(new DispatchRule.Indirect(2).indirectSlotIndex(), 2);
        assertEquals(
                new DispatchRule.WorkgroupDimensions(4, 2, 1),
                new DispatchRule.Custom(4, 2, 1).toDimensions()
        );
        assertEquals(HookPoint.BEFORE, HookPoint.fromApi(ShaderPackHookDescriptor.HookPoint.BEFORE));
        assertEquals(HookPoint.REPLACE, HookPoint.fromApi(ShaderPackHookDescriptor.HookPoint.REPLACE));
        assertEquals(HookPoint.AFTER, HookPoint.fromApi(ShaderPackHookDescriptor.HookPoint.AFTER));
    }

    @Test
    void resolvesBeforeReplaceAfterOrderingAndTieBreaksDeterministically() {
        RenderGraph graph = new RenderGraph()
                .addPass(TestRenderPassBuilder.pass("default_lighting")
                        .stage(RenderStageId.DEFERRED_LIGHTING).hook(HookPoint.REPLACE).priority(0)
                        .defaultPass(true).sideEffect(true).build())
                .addPass(TestRenderPassBuilder.pass("before_b")
                        .stage(RenderStageId.DEFERRED_LIGHTING).hook(HookPoint.BEFORE).priority(10)
                        .shaderPackPass().sideEffect(true).build())
                .addPass(TestRenderPassBuilder.pass("before_a")
                        .stage(RenderStageId.DEFERRED_LIGHTING).hook(HookPoint.BEFORE).priority(10)
                        .shaderPackPass().sideEffect(true).build())
                .addPass(TestRenderPassBuilder.pass("before_first")
                        .stage(RenderStageId.DEFERRED_LIGHTING).hook(HookPoint.BEFORE).priority(-5)
                        .shaderPackPass().sideEffect(true).build())
                .addPass(TestRenderPassBuilder.pass("replace_low")
                        .stage(RenderStageId.DEFERRED_LIGHTING).hook(HookPoint.REPLACE).priority(5)
                        .shaderPackPass().sideEffect(true).build())
                .addPass(TestRenderPassBuilder.pass("replace_high_b")
                        .stage(RenderStageId.DEFERRED_LIGHTING).hook(HookPoint.REPLACE).priority(20)
                        .shaderPackPass().sideEffect(true).build())
                .addPass(TestRenderPassBuilder.pass("replace_high_a")
                        .stage(RenderStageId.DEFERRED_LIGHTING).hook(HookPoint.REPLACE).priority(20)
                        .shaderPackPass().sideEffect(true).build())
                .addPass(TestRenderPassBuilder.pass("after_b")
                        .stage(RenderStageId.DEFERRED_LIGHTING).hook(HookPoint.AFTER).priority(1)
                        .shaderPackPass().sideEffect(true).build())
                .addPass(TestRenderPassBuilder.pass("after_a")
                        .stage(RenderStageId.DEFERRED_LIGHTING).hook(HookPoint.AFTER).priority(1)
                        .shaderPackPass().sideEffect(true).build());

        RenderGraph.CompiledRenderGraph compiled = graph.compile(1280, 720);
        List<String> ids = compiled.livePasses().stream().map(RenderPassSpec::id).toList();
        assertEquals(
                List.of("before_first", "before_a", "before_b", "replace_high_a", "after_a", "after_b"),
                ids
        );
    }

    @Test
    void rejectsDuplicatePassIds() {
        RenderGraph graph = new RenderGraph()
                .addPass(TestRenderPassBuilder.pass("dup_id").stage(RenderStageId.PREPARE).sideEffect(true).build());
        assertThrows(IllegalArgumentException.class, () ->
                graph.addPass(TestRenderPassBuilder.pass("dup_id").stage(RenderStageId.POST_PROCESS).build())
        );
    }

    @Test
    void backwardPruningDropsDeadPassesAndKeepsAllReadsAndWritesOfLivePasses() {
        RenderGraph graph = new RenderGraph()
                .addPass(TestRenderPassBuilder.pass("dead_gbuffer")
                        .stage(RenderStageId.GBUFFER_RESOLVE)
                        .writesStorage(CanonicalResource.GBUFFER_ALBEDO)
                        .build())
                .addPass(TestRenderPassBuilder.pass("live_vbuffer")
                        .stage(RenderStageId.LARRABEE_VBUFFER)
                        .readsSampled(CanonicalResource.HIZ_PYRAMID)
                        .writesStorage(CanonicalResource.VIS_BUFFER)
                        .writesStorage(CanonicalResource.CUSTOM_COLORTEX0) // unread write by a live pass
                        .build())
                .addPass(TestRenderPassBuilder.pass("present")
                        .stage(RenderStageId.PRESENT_RESOLVE)
                        .readsStorage(CanonicalResource.VIS_BUFFER)
                        .writesStorage(CanonicalResource.SCENE_COLOR)
                        .sideEffect(true)
                        .build());

        RenderGraph.CompiledRenderGraph compiled = graph.compile(1280, 720);
        assertEquals(List.of("live_vbuffer", "present"), compiled.livePasses().stream().map(RenderPassSpec::id).toList());
        assertTrue(compiled.prunedPassIds().contains("dead_gbuffer"));
        // Allocation invariant (Spec 3.5): liveResources includes ALL reads and writes of live passes
        assertTrue(compiled.liveResources().contains("hiz_pyramid"));
        assertTrue(compiled.liveResources().contains("vis_buffer"));
        assertTrue(compiled.liveResources().contains("custom_colortex0"));
        assertTrue(compiled.liveResources().contains("scene_color"));
        assertFalse(compiled.liveResources().contains("gbuffer_albedo"));
    }

    @Test
    void registryReallocatesOnFormatOverrideOrResizeAndReusesUnchangedHandles() {
        RecordingResourceAllocator allocator = new RecordingResourceAllocator();
        try (RenderResourceRegistry registry = new RenderResourceRegistry(allocator)) {
            RenderGraph graphA = new RenderGraph()
                    .addPass(TestRenderPassBuilder.pass("post")
                            .stage(RenderStageId.POST_PROCESS)
                            .writesStorage(CanonicalResource.CUSTOM_COLORTEX0)
                            .writesStorage(CanonicalResource.SCENE_COLOR)
                            .sideEffect(true)
                            .build());

            RenderGraph.CompiledRenderGraph compiledA = graphA.compile(1280, 720);
            assertTrue(registry.sync(compiledA, 1280, 720));
            long initialCustomHandle = registry.get("custom_colortex0").orElseThrow().handle();
            long initialSceneHandle = registry.get("scene_color").orElseThrow().handle();

            // Syncing identical graph & viewport should reuse handles (0 new allocations).
            assertFalse(registry.sync(compiledA, 1280, 720));
            assertEquals(initialCustomHandle, registry.get("custom_colortex0").orElseThrow().handle());

            // Spec 5.2.3 regression: Shader Pack format override on custom_colortex0 MUST reallocate!
            RenderGraph graphB = new RenderGraph()
                    .registerResourceSpec(CanonicalResource.CUSTOM_COLORTEX0
                            .toSpecWithFormat(1280, 720, VK10.VK_FORMAT_R8G8B8A8_UNORM))
                    .addPass(TestRenderPassBuilder.pass("post")
                            .stage(RenderStageId.POST_PROCESS)
                            .writesStorage(CanonicalResource.CUSTOM_COLORTEX0)
                            .writesStorage(CanonicalResource.SCENE_COLOR)
                            .sideEffect(true)
                            .build());

            assertTrue(registry.sync(graphB.compile(1280, 720), 1280, 720));
            assertNotEquals(initialCustomHandle, registry.get("custom_colortex0").orElseThrow().handle());
            assertEquals(initialSceneHandle, registry.get("scene_color").orElseThrow().handle());
            assertEquals(2L, allocator.allocationCountFor("custom_colortex0"));
            assertEquals(1L, allocator.destructionCountFor("custom_colortex0"));
            assertEquals(1L, allocator.allocationCountFor("scene_color"));

            // Viewport resize reallocates both.
            assertTrue(registry.sync(graphB.compile(1920, 1080), 1920, 1080));
            assertEquals(3L, allocator.allocationCountFor("custom_colortex0"));
            assertEquals(2L, allocator.allocationCountFor("scene_color"));
        }
    }

    @Test
    void registryDefersDestructionForThreeFramesBeforeReleasing() {
        RecordingResourceAllocator allocator = new RecordingResourceAllocator();
        try (RenderResourceRegistry registry = new RenderResourceRegistry(allocator, 3)) {
            RenderGraph graph = new RenderGraph()
                    .addPass(TestRenderPassBuilder.pass("post")
                            .stage(RenderStageId.POST_PROCESS)
                            .writesStorage(CanonicalResource.CUSTOM_COLORTEX0)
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
