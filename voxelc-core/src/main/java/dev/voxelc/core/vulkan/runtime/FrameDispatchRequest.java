package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DebugViewMode;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Immutable request DTO encapsulating all parameters for one World compute frame recorded by
 * {@link VulkanFrameExecutor#recordFrame(FrameDispatchRequest)}.
 */
public record FrameDispatchRequest(
        VkCommandBuffer cmd,
        VulkanComputePipelineSet pipelines,
        VmaVulkanRuntime runtime,
        DebugViewMode mode,
        int activeSectionSlots,
        ByteBuffer frameUniformsBytes,
        ByteBuffer shadingUniformsBytes,
        ByteBuffer skyCloudUniformsBytes,
        long blockAtlasView,
        long blockAtlasSampler,
        long lightmapView,
        long lightmapSampler,
        long dynamicQuadsBuffer,
        int dynamicQuadCount,
        boolean hasStaticGeneralQuads,
        long bindlessDescriptorSet,
        ComputeOutputTarget outputTarget,
        BackendStrategyBundle strategies,
        Runnable preBarrierTransfers,
        VulkanFrameExecutor.PassTimestampSink timestampSink
) {
    public FrameDispatchRequest {
        Objects.requireNonNull(cmd, "cmd");
        Objects.requireNonNull(pipelines, "pipelines");
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(frameUniformsBytes, "frameUniformsBytes");
        Objects.requireNonNull(shadingUniformsBytes, "shadingUniformsBytes");
        Objects.requireNonNull(strategies, "strategies");
    }
}
