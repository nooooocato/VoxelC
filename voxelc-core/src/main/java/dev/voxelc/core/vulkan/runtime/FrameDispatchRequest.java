package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.visibility.RenderDebugFilter;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Immutable request DTO encapsulating all parameters for one World compute frame recorded by {@link
 * VulkanFrameExecutor#recordFrame(FrameDispatchRequest)}.
 *
 * @param cmd active Vulkan command buffer
 * @param pipelines compiled compute pipeline set
 * @param runtime active VMA Vulkan runtime
 * @param mode debug/shading view mode
 * @param activeSectionSlots number of active section slots to dispatch
 * @param uniforms serialized 272-byte {@code FrameUniforms}, 80-byte {@code ShadingUniforms}, and
 *     optional 320-byte {@code SkyAndCloudUniforms}
 * @param externalTextures block atlas, lightmap, and bindless Set 2 descriptor handles
 * @param dynamicStream Stream 2 dynamic quad buffer/count and Stream 1 static general quad
 *     residency flag
 * @param outputTarget color/depth compute output target and layout contract (nullable -> internal
 *     fallback)
 * @param strategies backend execution strategies
 * @param preBarrierTransfers optional callback recording pre-barrier transfer commands
 * @param timestampSink optional GPU pass timestamp callback
 * @param vanillaSolidSeed optional Vanilla {@code executeSolid} fallback color/depth seed views and
 *     sampler
 */
public record FrameDispatchRequest(
        VkCommandBuffer cmd,
        VulkanComputePipelineSet pipelines,
        VmaVulkanRuntime runtime,
        DebugViewMode mode,
        int activeSectionSlots,
        UniformPayloads uniforms,
        ExternalTextures externalTextures,
        DynamicStreamInput dynamicStream,
        ComputeOutputTarget outputTarget,
        BackendStrategyBundle strategies,
        Runnable preBarrierTransfers,
        VulkanFrameExecutor.PassTimestampSink timestampSink,
        VanillaSolidSeedInput vanillaSolidSeed,
        RenderDebugFilter renderDebugFilter) {

    /**
     * Serialized little-endian uniform payloads (272B Frame, 80B Shading, optional 320B Sky/Cloud).
     *
     * @param frameUniformsBytes 272-byte serialized {@code FrameUniforms}
     * @param shadingUniformsBytes 80-byte serialized {@code ShadingUniforms}
     * @param skyCloudUniformsBytes optional 320-byte serialized {@code SkyAndCloudUniforms} ({@code
     *     null} when inactive)
     */
    public record UniformPayloads(
            ByteBuffer frameUniformsBytes,
            ByteBuffer shadingUniformsBytes,
            ByteBuffer skyCloudUniformsBytes) {
        public UniformPayloads {
            Objects.requireNonNull(frameUniformsBytes, "frameUniformsBytes");
            Objects.requireNonNull(shadingUniformsBytes, "shadingUniformsBytes");
        }

        public UniformPayloads(ByteBuffer frameUniformsBytes, ByteBuffer shadingUniformsBytes) {
            this(frameUniformsBytes, shadingUniformsBytes, null);
        }
    }

    /**
     * External host texture handles (block atlas, lightmap) and bindless Set 2 descriptor set.
     *
     * @param blockAtlasView native {@code VkImageView} handle for the block texture atlas ({@code
     *     0L} -> fallback)
     * @param blockAtlasSampler native {@code VkSampler} handle for the block texture atlas ({@code
     *     0L} -> fallback)
     * @param lightmapView native {@code VkImageView} handle for the lightmap texture ({@code 0L} ->
     *     fallback)
     * @param lightmapSampler native {@code VkSampler} handle for the lightmap texture ({@code 0L}
     *     -> fallback)
     * @param bindlessDescriptorSet native Set 2 bindless {@code VkDescriptorSet} handle ({@code 0L}
     *     if unused)
     */
    public record ExternalTextures(
            long blockAtlasView,
            long blockAtlasSampler,
            long lightmapView,
            long lightmapSampler,
            long bindlessDescriptorSet) {
        public static final ExternalTextures NONE = new ExternalTextures(0L, 0L, 0L, 0L, 0L);
    }

    /**
     * Stream 1/2 general and dynamic quad dispatch inputs.
     *
     * @param dynamicQuadsBuffer native {@code VkBuffer} handle backing Stream 2 dynamic quads
     *     ({@code 0L} if absent)
     * @param dynamicQuadOffset starting element offset within {@code dynamicQuadsBuffer}
     * @param dynamicQuadCount number of Stream 2 dynamic quads to dispatch
     * @param hasStaticGeneralQuads whether any resident section contains Stream 1 static general
     *     quads
     */
    public record DynamicStreamInput(
            long dynamicQuadsBuffer,
            int dynamicQuadOffset,
            int dynamicQuadCount,
            boolean hasStaticGeneralQuads) {
        public static final DynamicStreamInput EMPTY = new DynamicStreamInput(0L, 0, 0, false);
    }

    /**
     * Optional host color/depth image views seeded from Vanilla {@code executeSolid} fallback
     * prepass.
     *
     * @param colorView native {@code VkImageView} handle for Vanilla solid color ({@code 0L} if
     *     inactive)
     * @param depthView native {@code VkImageView} handle for Vanilla solid depth ({@code 0L} if
     *     inactive)
     * @param sampler native {@code VkSampler} handle used to sample the seed views ({@code 0L} if
     *     inactive)
     */
    public record VanillaSolidSeedInput(long colorView, long depthView, long sampler) {
        public static final VanillaSolidSeedInput NONE = new VanillaSolidSeedInput(0L, 0L, 0L);

        public boolean isActive() {
            return colorView != 0L && depthView != 0L && sampler != 0L;
        }
    }

    public FrameDispatchRequest {
        Objects.requireNonNull(cmd, "cmd");
        Objects.requireNonNull(pipelines, "pipelines");
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(uniforms, "uniforms");
        Objects.requireNonNull(externalTextures, "externalTextures");
        Objects.requireNonNull(dynamicStream, "dynamicStream");
        Objects.requireNonNull(strategies, "strategies");
        if (vanillaSolidSeed == null) {
            vanillaSolidSeed = VanillaSolidSeedInput.NONE;
        }
        if (renderDebugFilter == null) {
            renderDebugFilter = RenderDebugFilter.ALL;
        }
    }

    public FrameDispatchRequest(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet pipelines,
            VmaVulkanRuntime runtime,
            DebugViewMode mode,
            int activeSectionSlots,
            UniformPayloads uniforms,
            ExternalTextures externalTextures,
            DynamicStreamInput dynamicStream,
            ComputeOutputTarget outputTarget,
            BackendStrategyBundle strategies,
            Runnable preBarrierTransfers,
            VulkanFrameExecutor.PassTimestampSink timestampSink,
            VanillaSolidSeedInput vanillaSolidSeed) {
        this(
                cmd,
                pipelines,
                runtime,
                mode,
                activeSectionSlots,
                uniforms,
                externalTextures,
                dynamicStream,
                outputTarget,
                strategies,
                preBarrierTransfers,
                timestampSink,
                vanillaSolidSeed,
                RenderDebugFilter.ALL);
    }

    public FrameDispatchRequest(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet pipelines,
            VmaVulkanRuntime runtime,
            DebugViewMode mode,
            int activeSectionSlots,
            UniformPayloads uniforms,
            ExternalTextures externalTextures,
            DynamicStreamInput dynamicStream,
            ComputeOutputTarget outputTarget,
            BackendStrategyBundle strategies,
            Runnable preBarrierTransfers,
            VulkanFrameExecutor.PassTimestampSink timestampSink) {
        this(
                cmd,
                pipelines,
                runtime,
                mode,
                activeSectionSlots,
                uniforms,
                externalTextures,
                dynamicStream,
                outputTarget,
                strategies,
                preBarrierTransfers,
                timestampSink,
                VanillaSolidSeedInput.NONE,
                RenderDebugFilter.ALL);
    }

    public ByteBuffer frameUniformsBytes() {
        return uniforms.frameUniformsBytes();
    }

    public ByteBuffer shadingUniformsBytes() {
        return uniforms.shadingUniformsBytes();
    }

    public ByteBuffer skyCloudUniformsBytes() {
        return uniforms.skyCloudUniformsBytes();
    }

    public long blockAtlasView() {
        return externalTextures.blockAtlasView();
    }

    public long blockAtlasSampler() {
        return externalTextures.blockAtlasSampler();
    }

    public long lightmapView() {
        return externalTextures.lightmapView();
    }

    public long lightmapSampler() {
        return externalTextures.lightmapSampler();
    }

    public long bindlessDescriptorSet() {
        return externalTextures.bindlessDescriptorSet();
    }

    public long dynamicQuadsBuffer() {
        return dynamicStream.dynamicQuadsBuffer();
    }

    public int dynamicQuadCount() {
        return dynamicStream.dynamicQuadCount();
    }

    public boolean hasStaticGeneralQuads() {
        return dynamicStream.hasStaticGeneralQuads();
    }

    /** Starts a fluent builder for {@link FrameDispatchRequest}. */
    public static Builder builder() {
        return new Builder();
    }

    /** Fluent builder for {@link FrameDispatchRequest}. */
    public static final class Builder {
        private VkCommandBuffer cmd;
        private VulkanComputePipelineSet pipelines;
        private VmaVulkanRuntime runtime;
        private DebugViewMode mode;
        private int activeSectionSlots;
        private UniformPayloads uniforms;
        private ExternalTextures externalTextures = ExternalTextures.NONE;
        private DynamicStreamInput dynamicStream = DynamicStreamInput.EMPTY;
        private ComputeOutputTarget outputTarget;
        private BackendStrategyBundle strategies = BackendStrategyBundle.BASELINE;
        private Runnable preBarrierTransfers;
        private VulkanFrameExecutor.PassTimestampSink timestampSink;
        private VanillaSolidSeedInput vanillaSolidSeed = VanillaSolidSeedInput.NONE;
        private RenderDebugFilter renderDebugFilter = RenderDebugFilter.ALL;

        public Builder cmd(VkCommandBuffer cmd) {
            this.cmd = cmd;
            return this;
        }

        public Builder pipelines(VulkanComputePipelineSet pipelines) {
            this.pipelines = pipelines;
            return this;
        }

        public Builder runtime(VmaVulkanRuntime runtime) {
            this.runtime = runtime;
            return this;
        }

        public Builder mode(DebugViewMode mode) {
            this.mode = mode;
            return this;
        }

        public Builder activeSectionSlots(int slots) {
            this.activeSectionSlots = slots;
            return this;
        }

        public Builder uniforms(UniformPayloads uniforms) {
            this.uniforms = uniforms;
            return this;
        }

        public Builder uniforms(ByteBuffer frame, ByteBuffer shading, ByteBuffer skyCloud) {
            this.uniforms = new UniformPayloads(frame, shading, skyCloud);
            return this;
        }

        public Builder externalTextures(ExternalTextures textures) {
            this.externalTextures = textures;
            return this;
        }

        public Builder dynamicStream(DynamicStreamInput input) {
            this.dynamicStream = input;
            return this;
        }

        public Builder outputTarget(ComputeOutputTarget target) {
            this.outputTarget = target;
            return this;
        }

        public Builder strategies(BackendStrategyBundle strategies) {
            this.strategies = strategies;
            return this;
        }

        public Builder preBarrierTransfers(Runnable callback) {
            this.preBarrierTransfers = callback;
            return this;
        }

        public Builder timestampSink(VulkanFrameExecutor.PassTimestampSink sink) {
            this.timestampSink = sink;
            return this;
        }

        public Builder vanillaSolidSeed(VanillaSolidSeedInput seed) {
            this.vanillaSolidSeed = seed != null ? seed : VanillaSolidSeedInput.NONE;
            return this;
        }

        public Builder renderDebugFilter(RenderDebugFilter filter) {
            this.renderDebugFilter = filter != null ? filter : RenderDebugFilter.ALL;
            return this;
        }

        public FrameDispatchRequest build() {
            return new FrameDispatchRequest(
                    cmd,
                    pipelines,
                    runtime,
                    mode,
                    activeSectionSlots,
                    uniforms,
                    externalTextures,
                    dynamicStream,
                    outputTarget,
                    strategies,
                    preBarrierTransfers,
                    timestampSink,
                    vanillaSolidSeed,
                    renderDebugFilter);
        }
    }
}
