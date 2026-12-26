package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.FrameFlagBit;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.FramePassActivation;
import dev.voxelc.core.rendergraph.HandTileRoi;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.testutil.AllocationAssertions;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * L2 {@code ThreadMXBean} zero-allocation audit covering {@link FrameUniformsLayout} direct buffer
 * writes, {@link VulkanRenderGraphCommandSink#patchFrameFlags}, {@link
 * FrameResourceTableFiller#fill}, {@link FramePassActivation}, and {@link RenderGraphExecutor}.
 */
@Tag("integration")
final class FrameResourceTableZeroAllocIntegrationTest {

    @Test
    void directUniformWritePatchFlagsAndResourceTableFillAllocateZeroHeapBytes() {
        ViewportSizing sizing = ViewportSizing.compute(1920, 1080, 4096, 4096);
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
                        1920,
                        1080,
                        2);
        imgs[EngineGraphResource.CLOUD_LAYER.ordinal()] =
                new VmaVulkanRuntime.GpuImage(
                        0x8200L,
                        0L,
                        0x8201L,
                        new long[] {0x8201L},
                        0x8220L,
                        VK10.VK_FORMAT_R32G32_UINT,
                        1920,
                        1080,
                        1);
        ViewportResourceSet vr =
                ViewportResourceSet.empty(sizing).withViewportHandlesForTest(bufs, imgs);

        VmaVulkanRuntime.GpuImage fallbackImg =
                new VmaVulkanRuntime.GpuImage(
                        0x5000L,
                        0L,
                        0x5001L,
                        new long[] {0x5001L},
                        0x5002L,
                        VK10.VK_FORMAT_R8G8B8A8_UNORM,
                        1,
                        1,
                        1);
        FrameResourceTableFiller.SlotSource slotSource =
                new FrameResourceTableFiller.SlotSource() {
                    @Override
                    public long ringBufferHandle(EngineGraphResource res, boolean isHand) {
                        return isHand ? (0x2000L + res.ordinal()) : (0x1000L + res.ordinal());
                    }

                    @Override
                    public long poolBufferHandle(ArenaPoolId pool) {
                        return 0x3000L + pool.ordinal();
                    }

                    @Override
                    public long fallbackStorageBufferHandle() {
                        return 0x4009L;
                    }

                    @Override
                    public VmaVulkanRuntime.GpuImage fallbackSampledImage() {
                        return fallbackImg;
                    }
                };

        FrameResourceTable table = new FrameResourceTable(EngineGraphResource.COUNT);
        ComputeOutputTarget target =
                ComputeOutputTarget.internalFallback(
                        0x6000L,
                        0x6001L,
                        0x6002L,
                        0x6003L,
                        true,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        FrameDispatchRequest.ExternalTextures ext =
                new FrameDispatchRequest.ExternalTextures(
                        0x9100L, 0x9101L, 0x9200L, 0x9201L, 0x9300L);
        FrameDispatchRequest.VanillaSolidSeedInput seed =
                FrameDispatchRequest.VanillaSolidSeedInput.NONE;

        ByteBuffer worldSrc =
                ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer handSrc =
                ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer scratch =
                ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        HandTileRoi roi = new HandTileRoi(10, 10, 20, 20);
        int baseFlags = FrameUniformsLayout.packFrameFlags(256);

        long[] stubSets = new long[EngineGlobalDescriptorSet.TOTAL_SET_SLOTS];
        for (int i = 0; i < stubSets.length; i++) {
            stubSets[i] = 0xA000L + i;
        }
        EngineGlobalDescriptorSet.DescriptorOps noOpDescriptorOps =
                new EngineGlobalDescriptorSet.DescriptorOps() {
                    @Override
                    public long createLayout() {
                        return 0xA100L;
                    }

                    @Override
                    public long createPool() {
                        return 0xA200L;
                    }

                    @Override
                    public long[] allocateSets(long pool, long layout) {
                        return stubSets;
                    }

                    @Override
                    public void updateDescriptors(
                            long dstSet,
                            long dirtyMask,
                            int dirtyBufCount,
                            int dirtyImgCount,
                            long[] handles,
                            long[] samplers,
                            int[] layouts) {}

                    @Override
                    public void bindSet0(VkCommandBuffer cmd, long pipelineLayout, long set0) {}

                    @Override
                    public void destroy(long pool, long layout) {}
                };

        try (EngineGlobalDescriptorSet globalSet =
                new EngineGlobalDescriptorSet(noOpDescriptorOps)) {
            AllocationAssertions.assertZeroAllocations(
                    2_000,
                    100,
                    () -> {
                        FrameUniformsLayout.writeScalarBlocks(
                                worldSrc, 0, 0, 4, 0, 64, 0.5f, 0.5f, 0.5f, 128.0f, 1920, 1080, 60,
                                34, 2_097_152, 5, baseFlags, 4096, 1.0f, 0.05f, 0.15f, 4096.0f, 1,
                                11, 1920, 1080, 16, 8, 0, 0, 16384);
                        VulkanRenderGraphCommandSink.patchFrameFlags(
                                worldSrc, scratch, true, false, null);
                        FrameResourceTableFiller.fill(
                                table, slotSource, vr, target, 0x9001L, 0x9010L, ext, seed, false);
                        globalSet.updateAndBind(null, 0xB000L, 0, false, table);

                        FrameUniformsLayout.writeScalarBlocks(
                                handSrc,
                                0,
                                0,
                                0,
                                0,
                                0,
                                0.0f,
                                0.0f,
                                0.0f,
                                128.0f,
                                1920,
                                1080,
                                60,
                                34,
                                2_097_152,
                                5,
                                FrameFlagBit.NETHER_ENTITY_LIGHT.set(baseFlags, true),
                                4096,
                                1.0f,
                                0.02f,
                                0.15f,
                                4096.0f,
                                0,
                                11,
                                1920,
                                1080,
                                16,
                                8,
                                0,
                                0,
                                0);
                        VulkanRenderGraphCommandSink.patchFrameFlags(
                                handSrc, scratch, false, false, roi);
                        FrameResourceTableFiller.fill(
                                table, slotSource, vr, target, 0x9002L, 0x9020L, ext, seed, true);
                        globalSet.updateAndBind(null, 0xB000L, 0, true, table);
                        long _ =
                                FramePassActivation.worldMask(
                                        DebugViewMode.SHADED, true, 16, true, true, false);
                        long _ = FramePassActivation.handMask(DebugViewMode.SHADED, 8);
                    },
                    "FrameUniformsDirectWrite+PatchFrameFlags+FrameResourceTableFiller+EngineGlobalDescriptorSet");
        }
    }
}
