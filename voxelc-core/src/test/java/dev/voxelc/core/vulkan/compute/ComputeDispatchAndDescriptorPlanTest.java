package dev.voxelc.core.vulkan.compute;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComputeDispatchAndDescriptorPlanTest {

    @Test
    void enforcesStrictSet0OrderingInBuilderAndPlan() {
        DescriptorPlan plan = DescriptorPlan.builder()
                .ssbo("buf0")
                .ssbo("buf1")
                .sampler("samp0")
                .storageImage("img0")
                .pushConstants(16)
                .bindlessSet1(true)
                .build();

        assertEquals(2, plan.ssboCount());
        assertEquals(1, plan.samplerCount());
        assertEquals(1, plan.storageImageCount());
        assertEquals(4, plan.totalBindings());
        assertEquals(16, plan.pushConstantBytes());
        assertTrue(plan.usesBindlessSet1());

        // Builder rejects out-of-order declarations
        assertThrows(IllegalStateException.class, () ->
                DescriptorPlan.builder().sampler("s").ssbo("b")
        );
        assertThrows(IllegalStateException.class, () ->
                DescriptorPlan.builder().storageImage("i").sampler("s")
        );
        assertThrows(IllegalArgumentException.class, () ->
                DescriptorPlan.builder().ssbo("dup").ssbo("dup")
        );
        assertThrows(IllegalArgumentException.class, () ->
                DescriptorPlan.builder().pushConstants(6)
        );
    }

    @Test
    void definesAll14ComputePassesMatchingDualPsoPipeline() {
        assertEquals(14, ComputePassId.values().length);
        assertPassSchema(ComputePassId.CLEAR, 8, 0, 0, 0, false);
        assertPassSchema(ComputePassId.QUAD_SETUP, 13, 1, 0, 0, false);
        assertPassSchema(ComputePassId.QUAD_SETUP_GENERAL, 16, 2, 0, 0, true);
        assertPassSchema(ComputePassId.QUAD_SETUP_DYNAMIC, 11, 1, 0, 8, true);
        assertPassSchema(ComputePassId.TILE_PREFIX_SUM, 11, 0, 0, 0, false);
        assertPassSchema(ComputePassId.TILE_SCATTER, 5, 0, 0, 0, false);
        assertPassSchema(ComputePassId.RASTER_LARRABEE, 8, 0, 0, 0, false);
        assertPassSchema(ComputePassId.RASTER_LARRABEE_CUTOUT, 13, 1, 0, 0, true);
        assertPassSchema(ComputePassId.HIZ_BUILD, 1, 0, 8, 24, false);
        assertPassSchema(ComputePassId.BLIT_VOXEL, 11, 2, 2, 0, true);
        assertPassSchema(ComputePassId.BLIT_GENERAL, 10, 2, 2, 0, true);
        assertPassSchema(ComputePassId.ENV_SKY_CLOUDS, 3, 0, 2, 0, true);
        assertPassSchema(ComputePassId.DEBUG_BLIT, 7, 1, 2, 0, false);
        assertPassSchema(ComputePassId.RASTER_TRANSLUCENT, 14, 3, 2, 0, true);

        assertTrue(ComputePassId.RASTER_LARRABEE.requireSubgroupSize32());
        assertTrue(ComputePassId.RASTER_LARRABEE_CUTOUT.requireSubgroupSize32());
        assertTrue(ComputePassId.RASTER_TRANSLUCENT.requireSubgroupSize32());
        assertFalse(ComputePassId.CLEAR.requireSubgroupSize32());
    }

    @Test
    void pipelineRegistrySupportsAtomicReloadAndDeferredRetirement() {
        List<ComputePipelineHandle> destroyed = new ArrayList<>();
        ComputePipelineRegistry registry = new ComputePipelineRegistry(destroyed::add);

        assertFalse(registry.isComplete());
        long nextId = 1L;
        for (ComputePassId passId : ComputePassId.values()) {
            registry.install(makeHandle(passId, nextId++, 1L), 0L);
        }
        assertTrue(registry.isComplete());

        // Hot-reload CLEAR on frame 5 with retire delay 3 -> retires on frame 8
        ComputePipelineHandle oldClear = registry.require(ComputePassId.CLEAR);
        ComputePipelineHandle newClear = makeHandle(ComputePassId.CLEAR, 999L, 2L);
        registry.install(newClear, 5L, 3);
        assertEquals(newClear, registry.require(ComputePassId.CLEAR));

        assertEquals(0, registry.drainRetired(7L));
        assertEquals(1, registry.drainRetired(8L));
        assertEquals(List.of(oldClear), destroyed);

        registry.destroyAll();
        assertEquals(15, destroyed.size());
    }

    @Test
    void dispatchTemplateRecordsPhase1DirectAndPhase2IndirectSubgraphs() {
        ComputePipelineRegistry registry = new ComputePipelineRegistry(_ -> { });
        long handleId = 100L;
        for (ComputePassId passId : ComputePassId.values()) {
            registry.install(makeHandle(passId, handleId++, 1L), 0L);
        }

        RecordingComputeSink sink = new RecordingComputeSink();
        ComputeDispatchTemplate template = new ComputeDispatchTemplate(registry, sink);

        ComputeDispatchTemplate.BinAndRasterBindings bindings = new ComputeDispatchTemplate.BinAndRasterBindings(
                1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 23L, 18, 19, 20, 21, 22,
                101, 201, 102, 202, 5000L
        );
        ComputeDispatchTemplate.SubgraphTimestamps ts =
                new ComputeDispatchTemplate.SubgraphTimestamps(2, 3, 4, 5, 6, 7, 8, 9);

        // Phase 1: direct quad_setup (64 sections) + quad_setup_general (64 sections), hiZMipCount = 5 -> cutout indirect at (4 + 5) * 16 = 144
        template.recordBinAndRasterSubgraph(bindings, false, 64, 5, ts);
        assertEquals(
                List.of(
                        "ts:2", "bind:QUAD_SETUP", "push0:13/1/0", "dispatch:64,1,1",
                        "bind:QUAD_SETUP_GENERAL", "push0:16/2/0", "bindless:5000", "dispatch:64,1,1", "ts:3", "barrier",
                        "ts:4", "bind:TILE_PREFIX_SUM", "push0:11/0/0", "dispatch:2,1,1", "ts:5", "barrier",
                        "ts:6", "bind:TILE_SCATTER", "push0:5/0/0", "indirect:13@32", "ts:7", "barrier",
                        "ts:8", "bind:RASTER_LARRABEE", "push0:8/0/0", "indirect:13@0",
                        "bind:RASTER_LARRABEE_CUTOUT", "push0:13/1/0", "bindless:5000", "indirect:13@144", "ts:9", "barrier"
                ),
                sink.events
        );
        assertEquals(
                List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 14L, 16L, 19L, 20L, 15L),
                sink.pushedSsbos.get(ComputePassId.QUAD_SETUP));
        assertEquals(
                List.of(1L, 2L, 4L, 5L, 6L, 7L, 8L, 14L, 16L, 17L, 19L, 20L, 21L, 22L, 15L, 23L),
                sink.pushedSsbos.get(ComputePassId.QUAD_SETUP_GENERAL));
        assertEquals(
                List.of(1L, 5L, 9L, 8L, 11L, 12L, 19L, 16L),
                sink.pushedSsbos.get(ComputePassId.RASTER_LARRABEE));
        assertEquals(
                List.of(1L, 5L, 9L, 8L, 11L, 12L, 19L, 16L, 2L, 17L, 18L, 21L, 22L),
                sink.pushedSsbos.get(ComputePassId.RASTER_LARRABEE_CUTOUT));

        // Phase 2: indirect quad_setup + quad_setup_general at slot [3] (+48) and indirect tile_prefix_sum at (5 + 5) * 16 = 160
        sink.events.clear();
        template.recordBinAndRasterSubgraph(bindings, true, 0, 5, ComputeDispatchTemplate.SubgraphTimestamps.NONE);
        assertEquals(2L, sink.events.stream().filter("indirect:13@48"::equals).count());
        assertTrue(sink.events.contains("bind:QUAD_SETUP_GENERAL"));
        assertTrue(sink.events.contains("indirect:13@160"));
        assertTrue(sink.events.contains("indirect:13@32"));
        assertTrue(sink.events.contains("indirect:13@0"));
        assertTrue(sink.events.contains("indirect:13@144"));
    }

    @Test
    void recorderRejectsDescriptorAndPushConstantMismatches() {
        ComputePipelineRegistry registry = new ComputePipelineRegistry(_ -> { });
        registry.install(makeHandle(ComputePassId.HIZ_BUILD, 10L, 1L), 0L);

        ComputeDispatchTemplate template = new ComputeDispatchTemplate(registry, new RecordingComputeSink());

        // Missing push constants (HIZ_BUILD requires 24B)
        assertThrows(IllegalStateException.class, () ->
                template.pass(ComputePassId.HIZ_BUILD)
                        .ssbo(1L)
                        .storageImage(2L)
                        .storageImage(3L)
                        .storageImage(4L)
                        .storageImage(5L)
                        .storageImage(6L)
                        .storageImage(7L)
                        .storageImage(8L)
                        .storageImage(9L)
                        .dispatch(8, 8, 1)
        );

        // Wrong descriptor count
        assertThrows(IllegalStateException.class, () ->
                template.pass(ComputePassId.HIZ_BUILD)
                        .ssbo(1L)
                        .storageImage(2L)
                        .pushConstants(ByteBuffer.allocate(24))
                        .dispatch(8, 8, 1)
        );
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

    private static ComputePipelineHandle makeHandle(ComputePassId passId, long id, long generation) {
        return new ComputePipelineHandle(
                passId,
                id,
                id + 1000L,
                id + 2000L,
                id + 3000L,
                passId.descriptorPlan(),
                passId.requireSubgroupSize32(),
                generation
        );
    }

    private static final class RecordingComputeSink implements ComputePassRecorder.ComputeCommandSink {
        final List<String> events = new ArrayList<>();
        final Map<ComputePassId, List<Long>> pushedSsbos = new EnumMap<>(ComputePassId.class);

        @Override
        public void writeTimestamp(int queryIndex) {
            events.add("ts:" + queryIndex);
        }

        @Override
        public void bindPipeline(ComputePipelineHandle handle) {
            events.add("bind:" + handle.passId().name());
        }

        @Override
        public void pushDescriptorsSet0(
                ComputePipelineHandle handle,
                long[] ssboHandles,
                int ssboCount,
                long[] samplerViews,
                long[] samplerHandles,
                int samplerCount,
                long[] storageImgViews,
                int storageImgCount
        ) {
            events.add("push0:" + ssboCount + "/" + samplerCount + "/" + storageImgCount);
            List<Long> ssbos = new ArrayList<>(ssboCount);
            for (int i = 0; i < ssboCount; i++) {
                ssbos.add(ssboHandles[i]);
            }
            pushedSsbos.put(handle.passId(), List.copyOf(ssbos));
        }

        @Override
        public void bindBindlessSet1(ComputePipelineHandle handle, long bindlessSetHandle) {
            events.add("bindless:" + bindlessSetHandle);
        }

        @Override
        public void pushConstants(ComputePipelineHandle handle, ByteBuffer data) {
            events.add("pc:" + data.remaining());
        }

        @Override
        public void dispatch(int groupCountX, int groupCountY, int groupCountZ) {
            events.add("dispatch:" + groupCountX + "," + groupCountY + "," + groupCountZ);
        }

        @Override
        public void dispatchIndirect(long indirectBuffer, long byteOffset) {
            events.add("indirect:" + indirectBuffer + "@" + byteOffset);
        }

        @Override
        public void computeMemoryBarrier() {
            events.add("barrier");
        }
    }
}
