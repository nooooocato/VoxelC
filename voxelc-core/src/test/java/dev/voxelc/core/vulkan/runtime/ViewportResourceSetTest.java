package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for generic {@link EngineGraphResource.StorageClass#FRAME_RING} metadata and
 * ordinal-indexed World/Hand ring lookup on {@link ViewportResourceSet}.
 */
class ViewportResourceSetTest {

    @Test
    void frameRingMetadataDeclaresHandRingsOnlyForFrameAndShadingUniforms() {
        assertTrue(EngineGraphResource.U_FRAME.hasHandRing());
        assertTrue(EngineGraphResource.U_SHADING.hasHandRing());
        assertFalse(EngineGraphResource.U_SKY_CLOUD.hasHandRing());
        assertFalse(EngineGraphResource.SECTION_ORDER.hasHandRing());
        assertFalse(EngineGraphResource.VIS_BUFFER.hasHandRing());
        assertFalse(EngineGraphResource.HIZ_PYRAMID.hasHandRing());
    }

    @Test
    void ordinalIndexedRingLookupRoutesWorldAndHandSlotsAndRejectsInvalidQueries() {
        ViewportSizing sizing = ViewportSizing.compute(1280, 720, 4096, 4096);
        ViewportResourceSet empty = ViewportResourceSet.empty(sizing);
        assertNull(empty.ringBuffer(EngineGraphResource.U_FRAME, 0, false));
        assertNull(empty.ringBuffer(EngineGraphResource.U_FRAME, 0, true));

        VmaVulkanRuntime.GpuBuffer[][] worldRings =
                new VmaVulkanRuntime.GpuBuffer[EngineGraphResource.COUNT][];
        VmaVulkanRuntime.GpuBuffer[][] handRings =
                new VmaVulkanRuntime.GpuBuffer[EngineGraphResource.COUNT][];

        VmaVulkanRuntime.GpuBuffer uFrameW0 = new VmaVulkanRuntime.GpuBuffer(101L, 1L, 272L);
        VmaVulkanRuntime.GpuBuffer uFrameW1 = new VmaVulkanRuntime.GpuBuffer(102L, 2L, 272L);
        VmaVulkanRuntime.GpuBuffer uFrameH0 = new VmaVulkanRuntime.GpuBuffer(201L, 3L, 272L);
        VmaVulkanRuntime.GpuBuffer uFrameH1 = new VmaVulkanRuntime.GpuBuffer(202L, 4L, 272L);
        VmaVulkanRuntime.GpuBuffer uShadingW0 = new VmaVulkanRuntime.GpuBuffer(301L, 5L, 80L);
        VmaVulkanRuntime.GpuBuffer uShadingH0 = new VmaVulkanRuntime.GpuBuffer(401L, 6L, 80L);
        VmaVulkanRuntime.GpuBuffer uSkyW0 = new VmaVulkanRuntime.GpuBuffer(501L, 7L, 320L);
        VmaVulkanRuntime.GpuBuffer secOrderW0 = new VmaVulkanRuntime.GpuBuffer(601L, 8L, 1024L);

        worldRings[EngineGraphResource.U_FRAME.ordinal()] =
                new VmaVulkanRuntime.GpuBuffer[] {uFrameW0, uFrameW1};
        handRings[EngineGraphResource.U_FRAME.ordinal()] =
                new VmaVulkanRuntime.GpuBuffer[] {uFrameH0, uFrameH1};
        worldRings[EngineGraphResource.U_SHADING.ordinal()] =
                new VmaVulkanRuntime.GpuBuffer[] {uShadingW0};
        handRings[EngineGraphResource.U_SHADING.ordinal()] =
                new VmaVulkanRuntime.GpuBuffer[] {uShadingH0};
        worldRings[EngineGraphResource.U_SKY_CLOUD.ordinal()] =
                new VmaVulkanRuntime.GpuBuffer[] {uSkyW0};
        worldRings[EngineGraphResource.SECTION_ORDER.ordinal()] =
                new VmaVulkanRuntime.GpuBuffer[] {secOrderW0};

        ViewportResourceSet vr = empty.withFrameRingsForTest(worldRings, handRings);

        assertSame(uFrameW0, vr.ringBuffer(EngineGraphResource.U_FRAME, 0, false));
        assertSame(uFrameW1, vr.ringBuffer(EngineGraphResource.U_FRAME, 1, false));
        assertSame(uFrameW0, vr.ringBuffer(EngineGraphResource.U_FRAME, 2, false));
        assertSame(uFrameH0, vr.ringBuffer(EngineGraphResource.U_FRAME, 0, true));
        assertSame(uFrameH1, vr.ringBuffer(EngineGraphResource.U_FRAME, 3, true));

        assertSame(uShadingW0, vr.ringBuffer(EngineGraphResource.U_SHADING, 0, false));
        assertSame(uShadingH0, vr.ringBuffer(EngineGraphResource.U_SHADING, 0, true));

        assertSame(uSkyW0, vr.ringBuffer(EngineGraphResource.U_SKY_CLOUD, 0, false));
        assertNull(vr.ringBuffer(EngineGraphResource.U_SKY_CLOUD, 0, true));

        assertSame(secOrderW0, vr.ringBuffer(EngineGraphResource.SECTION_ORDER, 0, false));
        assertNull(vr.ringBuffer(EngineGraphResource.SECTION_ORDER, 0, true));

        assertNull(vr.ringBuffer(EngineGraphResource.VIS_BUFFER, 0, false));
        assertEquals(sizing, vr.sizing());
        assertThrows(NullPointerException.class, () -> vr.ringBuffer(null, 0, false));
    }
}
