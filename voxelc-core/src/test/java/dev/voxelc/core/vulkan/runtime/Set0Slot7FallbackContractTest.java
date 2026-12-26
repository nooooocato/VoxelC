package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Verifies Set 0 binding 7 binds cleanly to the 64 B {@code fallbackStorageBuffer} with zero VMA
 * arena pool allocation after {@code uStaticGeneralLodSidecars} physical retirement.
 */
@Tag("contract")
final class Set0Slot7FallbackContractTest {

    @Test
    void set0Binding7Binds64ByteFallbackStorageBuffer() {
        EngineGraphResource slot7 = EngineGraphResource.bySet0Binding(7);
        assertNull(
                slot7.arenaPoolId(),
                "Set 0 [7] must not map to an ArenaPoolId after 64 MiB sidecar retirement");

        long fallbackHandle = 0xCAFE_0077L;
        ViewportSizing sizing = ViewportSizing.compute(1280, 720, 4096, 4096);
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
        ViewportResourceSet vr =
                ViewportResourceSet.empty(sizing).withViewportHandlesForTest(bufs, imgs);
        ComputeOutputTarget target =
                ComputeOutputTarget.internalFallback(
                        0x6000L,
                        0x6001L,
                        0x6002L,
                        0x6003L,
                        true,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);

        FrameResourceTable table = new FrameResourceTable(EngineGraphResource.COUNT);
        FrameResourceTableFiller.fill(
                table,
                new FrameResourceTableFiller.SlotSource() {
                    @Override
                    public long ringBufferHandle(EngineGraphResource res, boolean isHand) {
                        return 0x1000L + res.ordinal();
                    }

                    @Override
                    public long poolBufferHandle(ArenaPoolId pool) {
                        return 0x2000L + pool.ordinal();
                    }

                    @Override
                    public long fallbackStorageBufferHandle() {
                        return fallbackHandle;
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
                },
                vr,
                target,
                0x9001L,
                0x9100L,
                new FrameDispatchRequest.ExternalTextures(0L, 0L, 0L, 0L, 0x7000L),
                FrameDispatchRequest.VanillaSolidSeedInput.NONE,
                false);

        assertEquals(
                fallbackHandle,
                table.bufferHandle(slot7.ordinal()),
                "Set 0 [7] must bind cleanly to the 64 B fallbackStorageBuffer");
    }
}
