package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.DispatchRule;
import dev.voxelc.core.rendergraph.HandTileRoi;
import dev.voxelc.core.rendergraph.RenderGraphCommandSink;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Thin production entry point delegating World and First-Person Hand frame recording to the
 * unified {@link RenderGraphExecutor} and {@link VulkanRenderGraphCommandSink}.
 */
public final class VulkanFrameExecutor {

    /** Callback for recording per-pass Vulkan GPU timestamp queries around each compute pass. */
    @FunctionalInterface
    public interface PassTimestampSink {
        void record(GpuPassId pass, boolean isStart);
    }

    record FrameRecordContext(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet pipelines,
            VmaVulkanRuntime runtime,
            ViewportResourceSet vr,
            ComputeOutputTarget target,
            long activeVisBuffer,
            int effectiveShaderModeId,
            long frameUniformsBuffer,
            long shadingUniformsBuffer,
            long dynBuf,
            long atlasView,
            long atlasSmp,
            long lmView,
            long lmSmp,
            long bindlessDescriptorSet,
            long vanillaSolidColorView,
            long vanillaSolidDepthView,
            long vanillaSolidSampler,
            PassTimestampSink timestampSink
    ) {
    }

    private VulkanFrameExecutor() {
    }

    /** Returns {@code true} if {@code mode} should execute the compute pipeline. */
    public static boolean shouldRecordMode(DebugViewMode mode) {
        return mode != null && mode.isEnabled();
    }

    /** Returns {@code true} when {@code blit_general} must execute for Stream 1 or Stream 2 quads. */
    public static boolean shouldDispatchBlitGeneral(boolean hasStaticGeneralQuads, int dynamicQuadCount) {
        return hasStaticGeneralQuads || dynamicQuadCount > 0;
    }

    /** Computes the workgroup count for {@code clearMain} ({@code localX = 64}). */
    public static int clearDispatchGroups(int width, int height, boolean usesStorageImage) {
        return DispatchRule.clearDispatchGroups(width, height, usesStorageImage);
    }

    /** Records the full VoxelC compute pipeline for one World frame via {@link RenderGraphExecutor}. */
    public static void recordFrame(FrameDispatchRequest req) {
        Objects.requireNonNull(req, "req");
        if (!shouldRecordMode(req.mode())) {
            return;
        }
        VmaVulkanRuntime runtime = req.runtime();
        ViewportResourceSet vr = runtime.viewportResources();
        if (vr == null) {
            throw new IllegalStateException("ViewportResourceSet must be allocated before recordFrame");
        }
        ComputeOutputTarget target = req.outputTarget() != null
                ? req.outputTarget()
                : vr.toComputeOutputTarget(
                        runtime.viewportImagesInitialized(), ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        validateUniformSizes(req.frameUniformsBytes(), req.shadingUniformsBytes());
        boolean dispatchSkyClouds = req.skyCloudUniformsBytes() != null
                && req.pipelines().get(ComputePassId.ENV_SKY_CLOUDS) != null;
        if (req.skyCloudUniformsBytes() != null
                && req.skyCloudUniformsBytes().remaining() != SkyAndCloudUniformsLayout.BYTE_SIZE) {
            throw new IllegalArgumentException("Expected " + SkyAndCloudUniformsLayout.BYTE_SIZE
                    + "B SkyAndCloudUniforms, got " + req.skyCloudUniformsBytes().remaining());
        }

        int hiZMode = req.frameUniformsBytes().getInt(
                req.frameUniformsBytes().position() + FrameUniformsLayout.OFFSET_HIZ_PARAMS);
        FrameDispatchRequest.VanillaSolidSeedInput vanillaSeed = req.vanillaSolidSeed();
        boolean hasVanillaSolidSeed = req.mode().isShaded()
                && vanillaSeed.isActive()
                && req.pipelines().get(ComputePassId.SEED_VANILLA_SOLID) != null;
        int effectiveShaderModeId = req.frameUniformsBytes().getInt(
                req.frameUniformsBytes().position() + FrameUniformsLayout.OFFSET_BIN_AND_DEBUG + 4);
        long worldVisBuf = vr.worldVisBuffer(runtime.activeFrameIndex()).buffer();
        FrameRecordContext ctx = buildContext(
                req.cmd(), req.pipelines(), runtime, vr, target, worldVisBuf, effectiveShaderModeId,
                runtime.activeFrameUniforms().buffer(),
                runtime.activeShadingUniforms().buffer(),
                req.dynamicQuadsBuffer() != 0L ? req.dynamicQuadsBuffer()
                        : VulkanFrameDescriptorBinder.poolOrFallback(
                                runtime, ArenaPoolId.STATIC_GENERAL_QUAD, worldVisBuf),
                req.externalTextures(), vanillaSeed, req.timestampSink());

        VulkanRenderGraphCommandSink sink = runtime.commandSink();
        sink.bind(ctx, req.frameUniformsBytes(), req.shadingUniformsBytes(),
                req.skyCloudUniformsBytes(), dispatchSkyClouds, hasVanillaSolidSeed, null, req.preBarrierTransfers());

        DebugViewMode mode = req.mode();
        boolean runPhase2 = runtime.phase2SkipPolicy().shouldExecutePhase2(
                hiZMode, req.frameUniformsBytes(), runtime.hasPendingUploads(), req.dynamicQuadCount());
        if (mode.isShaded() && target.initialColorLayout() < 0) {
            throw new IllegalArgumentException("Invalid target layout");
        }

        RenderGraphExecutor executor = runtime.renderGraphExecutor(
                vr.sizing().width(), vr.sizing().height(), false);
        executeWorldWithSink(executor, new RenderGraphExecutor.ExecutionParams(
                mode, req.activeSectionSlots(), req.dynamicQuadCount(), 0,
                req.hasStaticGeneralQuads(), runPhase2, dispatchSkyClouds,
                runtime.viewportImagesInitialized(), target, hasVanillaSolidSeed), sink);
    }

    /** Records an isolated Stream 2 First-Person Hand compute sub-frame via {@link RenderGraphExecutor}. */
    public static void recordHandSubFrame(HandSubFrameRequest req) {
        Objects.requireNonNull(req, "req");
        if (req.dynamicQuadCount() <= 0 || req.dynamicQuadsBuffer() == 0L || !shouldRecordMode(req.mode())) {
            return;
        }
        VmaVulkanRuntime runtime = req.runtime();
        ViewportResourceSet vr = runtime.viewportResources();
        if (vr == null) {
            return;
        }
        validateUniformSizes(req.handFrameUniformsBytes(), req.handShadingUniformsBytes());
        HandTileRoi resolvedRoi = req.handTileRoi() != null
                ? req.handTileRoi().clampToViewport(vr.sizing().width(), vr.sizing().height())
                : HandTileRoi.fullScreen(vr.sizing().width(), vr.sizing().height());
        int effectiveShaderModeId = req.handFrameUniformsBytes().getInt(
                req.handFrameUniformsBytes().position() + FrameUniformsLayout.OFFSET_BIN_AND_DEBUG + 4);
        long handVisBuf = vr.handVisBuffer(runtime.activeFrameIndex()).buffer();
        FrameRecordContext ctx = buildContext(
                req.cmd(), req.pipelines(), runtime, vr, req.outputTarget(), handVisBuf, effectiveShaderModeId,
                runtime.activeHandFrameUniforms().buffer(),
                runtime.activeHandShadingUniforms().buffer(),
                req.dynamicQuadsBuffer(),
                req.externalTextures(), FrameDispatchRequest.VanillaSolidSeedInput.NONE, req.timestampSink());
        VulkanRenderGraphCommandSink sink = runtime.commandSink();
        sink.bind(ctx, req.handFrameUniformsBytes(), req.handShadingUniformsBytes(),
                null, false, false, resolvedRoi, req.preBarrierTransfers());

        RenderGraphExecutor executor = runtime.renderGraphExecutor(
                vr.sizing().width(), vr.sizing().height(), false);
        executeHandWithSink(executor, new RenderGraphExecutor.ExecutionParams(
                req.mode(), 0, req.dynamicQuadCount(), req.dynamicQuadOffset(),
                false, false, false, true, req.outputTarget(), false, resolvedRoi), sink);
    }

    /** Headless-testable World execution entrypoint driving {@link RenderGraphExecutor}. */
    public static void executeWorldWithSink(
            RenderGraphExecutor executor,
            RenderGraphExecutor.ExecutionParams params,
            RenderGraphCommandSink sink
    ) {
        executor.executeWorld(params, sink);
    }

    /** Headless-testable Hand sub-frame execution entrypoint driving {@link RenderGraphExecutor}. */
    public static void executeHandWithSink(
            RenderGraphExecutor executor,
            RenderGraphExecutor.ExecutionParams params,
            RenderGraphCommandSink sink
    ) {
        executor.executeHand(params, sink);
    }

    /** Returns the byte offset into {@code indirectDispatchArgs} for Phase 2 conditional Hi-Z stage {@code mip}. */
    public static long hiZBuildIndirectOffset(int mip) {
        if (mip < 0) {
            throw new IllegalArgumentException("mip must be >= 0: " + mip);
        }
        return (4L + mip) * 16L;
    }

    /** Returns the byte offset into {@code indirectDispatchArgs} for {@link ComputePassId#RASTER_LARRABEE_CUTOUT}. */
    public static long indirectRasterLarrabeeCutoutOffset(int hiZMipCount) {
        return DispatchRule.indirectRasterLarrabeeCutoutOffset(hiZMipCount);
    }

    /** Returns the byte offset into {@code indirectDispatchArgs} for Phase-2 indirect {@link ComputePassId#TILE_PREFIX_SUM}. */
    public static long indirectPhase2PrefixSumOffset(int hiZMipCount) {
        return DispatchRule.indirectPhase2PrefixSumOffset(hiZMipCount);
    }

    /** Records a {@link GpuPassId#PHASE2} GPU timestamp boundary when a sink is present. */
    public static void markPhase2Timestamp(PassTimestampSink sink, boolean isStart) {
        if (sink != null) {
            sink.record(GpuPassId.PHASE2, isStart);
        }
    }

    static boolean isKnownDescriptorBinding(DescriptorPlan.DescriptorBinding binding) {
        return VulkanFrameDescriptorBinder.isKnownDescriptorBinding(binding);
    }

    private static void validateUniformSizes(ByteBuffer frameUniformsBytes, ByteBuffer shadingUniformsBytes) {
        if (frameUniformsBytes.remaining() != FrameUniformsLayout.BYTE_SIZE) {
            throw new IllegalArgumentException("Expected " + FrameUniformsLayout.BYTE_SIZE
                    + "B FrameUniforms, got " + frameUniformsBytes.remaining());
        }
        if (shadingUniformsBytes.remaining() != ShadingUniformsLayout.BYTE_SIZE) {
            throw new IllegalArgumentException("Expected 80B ShadingUniforms, got " + shadingUniformsBytes.remaining());
        }
    }

    private static FrameRecordContext buildContext(
            VkCommandBuffer cmd, VulkanComputePipelineSet pipelines, VmaVulkanRuntime runtime,
            ViewportResourceSet vr, ComputeOutputTarget target, long activeVisBuffer, int effectiveShaderModeId,
            long frameBuf, long shadingBuf,
            long dynBuf, FrameDispatchRequest.ExternalTextures textures,
            FrameDispatchRequest.VanillaSolidSeedInput vanillaSeed, PassTimestampSink tsSink
    ) {
        boolean needsFallback = textures.blockAtlasView() == 0L
                || textures.blockAtlasSampler() == 0L
                || textures.lightmapView() == 0L
                || textures.lightmapSampler() == 0L
                || vanillaSeed.colorView() == 0L
                || vanillaSeed.depthView() == 0L
                || vanillaSeed.sampler() == 0L;
        VmaVulkanRuntime.GpuImage fallbackTex = needsFallback ? runtime.fallbackSampledImage() : null;
        long atlasView = textures.blockAtlasView() != 0L ? textures.blockAtlasView() : fallbackTex.fullView();
        long atlasSmp = textures.blockAtlasSampler() != 0L ? textures.blockAtlasSampler() : fallbackTex.sampler();
        long lmView = textures.lightmapView() != 0L ? textures.lightmapView() : fallbackTex.fullView();
        long lmSmp = textures.lightmapSampler() != 0L ? textures.lightmapSampler() : fallbackTex.sampler();
        long vsColor = vanillaSeed.colorView() != 0L ? vanillaSeed.colorView() : fallbackTex.fullView();
        long vsDepth = vanillaSeed.depthView() != 0L ? vanillaSeed.depthView() : fallbackTex.fullView();
        long vsSmp = vanillaSeed.sampler() != 0L ? vanillaSeed.sampler() : fallbackTex.sampler();
        return new FrameRecordContext(
                cmd, pipelines, runtime, vr, target, activeVisBuffer, effectiveShaderModeId, frameBuf, shadingBuf,
                dynBuf, atlasView, atlasSmp, lmView, lmSmp,
                textures.bindlessDescriptorSet(), vsColor, vsDepth, vsSmp, tsSink);
    }
}
