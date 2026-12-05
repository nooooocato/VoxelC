package dev.voxelc.adapter.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.backend.vulkan.RenderpearlHandleUnwrapper;
import dev.voxelc.adapter.backend.vulkan.RenderpearlResolveBridge;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.vulkan.runtime.BackendStrategyBundle;
import dev.voxelc.core.vulkan.runtime.HandSubFrameRequest;
import dev.voxelc.core.vulkan.runtime.ViewportResourceSet;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.core.vulkan.runtime.VulkanBindlessDescriptorSet;
import dev.voxelc.core.vulkan.runtime.VulkanComputePipelineSet;
import dev.voxelc.core.vulkan.runtime.VulkanDynamicQuadRing;
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import org.joml.Matrix4f;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Packs sky/cloud uniforms for world frames and executes isolated Stream 2 first-person hand
 * compute sub-frames for {@link VoxelCGpuBridge}.
 */
final class GpuHandAndSkyPassExecutor {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());

    private final ByteBuffer skyCloudUniformsBuf =
            ByteBuffer.allocateDirect(SkyAndCloudUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer handFrameUniformsBuf =
            ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer handShadingUniformsBuf =
            ByteBuffer.allocateDirect(ShadingUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final SkyAndCloudExtractor skyAndCloudExtractor;

    private boolean loggedFirstSkyClouds;
    private boolean loggedFirstHandDispatch;

    GpuHandAndSkyPassExecutor(SkyAndCloudExtractor skyAndCloudExtractor) {
        this.skyAndCloudExtractor = Objects.requireNonNull(skyAndCloudExtractor, "skyAndCloudExtractor");
    }

    ByteBuffer prepareSkyCloudUniforms(
            DebugViewMode mode,
            long frameIndex,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            VoxelCRegistrySync registrySync
    ) {
        if (!mode.isShaded()) {
            return null;
        }
        SkyAndCloudExtractor.CapturedSkyCloudState skyState = skyAndCloudExtractor.latestState();
        SkyAndCloudExtractor.SkyTextureBindings skyTex = skyAndCloudExtractor.resolveTextures(
                registrySync, skyState != null ? skyState.moonPhaseName() : null);
        SkyAndCloudUniformsLayout.SkyAndCloudUniforms skyUniforms =
                SkyAndCloudExtractor.buildUniforms(camFrame, skyState, skyTex);
        SkyAndCloudUniformsLayout.SkyAtmosphere atmos = skyUniforms.atmosphere();
        SkyAndCloudUniformsLayout.CloudConfig clouds = skyUniforms.clouds();
        SkyAndCloudUniformsLayout.CelestialSprites sprites = skyUniforms.sprites();
        if (!loggedFirstSkyClouds && skyState != null
                && (atmos.skyMode() != SkyAndCloudUniformsLayout.SKY_MODE_NONE || frameIndex >= 5L)) {
            loggedFirstSkyClouds = true;
            LOGGER.info(
                    "VoxelC first ENV_SKY_CLOUDS frame: skyMode={}, flags=0x{}, cloudMode={}, cloudH={}, camY={}, cloudRange={}, cloudEnd={}, slots=[cel={}, end={}, cloud={} ({}x{})], cloudRgb=({}, {}, {}).",
                    atmos.skyMode(), Integer.toHexString(atmos.flags()),
                    skyState.cloudMode(), clouds.height(), clouds.camPosY(),
                    clouds.maxDistBlocks(), camFrame.cloudEnd(),
                    sprites.celestialsSlot(), sprites.endSkySlot(), sprites.cloudsTexSlot(),
                    clouds.texW(), clouds.texH(),
                    clouds.r(), clouds.g(), clouds.b());
        }
        skyCloudUniformsBuf.clear();
        SkyAndCloudUniformsLayout.writeTo(skyUniforms, skyCloudUniformsBuf, 0);
        skyCloudUniformsBuf.position(0).limit(SkyAndCloudUniformsLayout.BYTE_SIZE);
        return skyCloudUniformsBuf;
    }

    boolean executeHandSubFrame(
            VkCommandBuffer cmd,
            VmaVulkanRuntime runtime,
            VulkanComputePipelineSet pipelines,
            RenderpearlResolveBridge resolveBridge,
            VulkanDynamicQuadRing dynamicQuadRing,
            VulkanBindlessDescriptorSet bindlessDescriptorSet,
            BackendStrategyBundle activeStrategies,
            RenderTarget mainTarget,
            boolean diffCompare,
            long frameIndex,
            DebugViewMode mode,
            TerrainConfig config,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            Matrix4f hudProjection,
            float elapsedSeconds,
            int viewportWidth,
            int viewportHeight,
            int heavyTileChunkQuads,
            int microMaxPixels,
            int microCutoutMaxPixels,
            int handQuadOffset,
            int handQuadCount,
            VulkanFrameExecutor.PassTimestampSink timestampSink
    ) {
        if (handQuadCount <= 0
                || runtime == null
                || pipelines == null
                || resolveBridge == null
                || camFrame == null
                || mainTarget == null
                || !VulkanFrameExecutor.shouldRecordMode(mode)) {
            return false;
        }
        ViewportResourceSet vr = runtime.viewportResources();
        if (vr == null) {
            return false;
        }
        if (!vr.hasInternalOverlayImages() && !resolveBridge.hasDirectLdrTarget()) {
            vr = runtime.ensureInternalOverlayTargets();
        }
        int w = Math.max(1, viewportWidth);
        int h = Math.max(1, viewportHeight);
        resolveBridge.ensureTargets(w, h, diffCompare, frameIndex);
        int effectiveShaderModeId = diffCompare ? DebugViewMode.SHADED.shaderModeId() : mode.shaderModeId();
        int frameFlags = FrameUniformsLayout.packFrameFlags(heavyTileChunkQuads);
        float maxWorkItems = vr.sizing().maxWorkItemsPerBin();

        FrameUniformsLayout.FrameUniforms handFrameUniforms = RenderpearlCameraExtractor.buildHandFrameUniforms(
                camFrame, hudProjection, config, effectiveShaderModeId, frameFlags,
                elapsedSeconds, maxWorkItems, microMaxPixels, microCutoutMaxPixels);
        ShadingUniformsLayout.ShadingUniforms handShadingUniforms =
                RenderpearlCameraExtractor.buildHandShadingUniforms(camFrame);

        handFrameUniformsBuf.clear();
        FrameUniformsLayout.writeTo(handFrameUniforms, handFrameUniformsBuf, 0);
        handFrameUniformsBuf.position(0).limit(FrameUniformsLayout.BYTE_SIZE);

        handShadingUniformsBuf.clear();
        ShadingUniformsLayout.writeTo(handShadingUniforms, handShadingUniformsBuf, 0);
        handShadingUniformsBuf.position(0).limit(ShadingUniformsLayout.BYTE_SIZE);

        HostGraphicsPort.SamplerImageHandles atlas = RenderpearlHandleUnwrapper.unwrapBlockAtlas();
        HostGraphicsPort.SamplerImageHandles lightmap = RenderpearlHandleUnwrapper.unwrapLightmap();
        long dynamicBufHandle = dynamicQuadRing != null ? dynamicQuadRing.activeDeviceBufferHandle() : 0L;
        long bindlessSetHandle = bindlessDescriptorSet != null ? bindlessDescriptorSet.descriptorSet() : 0L;
        var outputTarget = resolveBridge.acquireComputeOutputTarget(
                false, vr, runtime.viewportImagesInitialized());

        VulkanFrameExecutor.recordHandSubFrame(new HandSubFrameRequest(
                cmd,
                pipelines,
                runtime,
                mode,
                handFrameUniformsBuf,
                handShadingUniformsBuf,
                atlas.imageViewHandle(),
                atlas.samplerHandle(),
                lightmap.imageViewHandle(),
                lightmap.samplerHandle(),
                dynamicBufHandle,
                handQuadOffset,
                handQuadCount,
                bindlessSetHandle,
                outputTarget,
                activeStrategies,
                () -> {
                    if (dynamicQuadRing != null) {
                        dynamicQuadRing.flushPendingCopy(cmd);
                    }
                },
                timestampSink));

        long internalColorImg = vr.images().overlayColor() != null ? vr.images().overlayColor().image() : 0L;
        long internalDepthImg = vr.images().overlayDepth() != null ? vr.images().overlayDepth().image() : 0L;
        resolveBridge.copyFromInternalOverlayIfNeeded(
                cmd, internalColorImg, internalDepthImg, w, h, false);
        if (diffCompare) {
            resolveBridge.resolveHandDiffToMainTarget(mainTarget);
        } else {
            resolveBridge.resolveHandToMainTarget(mode, mainTarget);
        }
        if (!loggedFirstHandDispatch) {
            loggedFirstHandDispatch = true;
            LOGGER.info(
                    "VoxelC first FIRST_PERSON_HAND sub-frame resolved (offset={}, count={}, hasHudProj={}, diffCompare={}).",
                    handQuadOffset, handQuadCount, hudProjection != null, diffCompare);
        }
        return true;
    }
}
