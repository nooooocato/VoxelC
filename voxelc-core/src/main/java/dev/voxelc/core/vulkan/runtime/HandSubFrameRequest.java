package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DebugViewMode;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Immutable request DTO encapsulating all parameters for an isolated Stream 2 First-Person Hand
 * compute sub-frame recorded by {@link VulkanFrameExecutor#recordDynamicSubFrame(HandSubFrameRequest)}.
 */
public record HandSubFrameRequest(
        VkCommandBuffer cmd,
        VulkanComputePipelineSet pipelines,
        VmaVulkanRuntime runtime,
        DebugViewMode mode,
        ByteBuffer handFrameUniformsBytes,
        ByteBuffer handShadingUniformsBytes,
        long blockAtlasView,
        long blockAtlasSampler,
        long lightmapView,
        long lightmapSampler,
        long dynamicQuadsBuffer,
        int dynamicQuadOffset,
        int dynamicQuadCount,
        long bindlessDescriptorSet,
        ComputeOutputTarget outputTarget,
        BackendStrategyBundle strategies,
        Runnable preBarrierTransfers,
        VulkanFrameExecutor.PassTimestampSink timestampSink
) {
    public HandSubFrameRequest {
        Objects.requireNonNull(cmd, "cmd");
        Objects.requireNonNull(pipelines, "pipelines");
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(handFrameUniformsBytes, "handFrameUniformsBytes");
        Objects.requireNonNull(handShadingUniformsBytes, "handShadingUniformsBytes");
        Objects.requireNonNull(outputTarget, "outputTarget");
        Objects.requireNonNull(strategies, "strategies");
    }
}
