package dev.voxelc.adapter.render;

import dev.voxelc.adapter.backend.vulkan.RenderpearlResolveBridge;
import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.vulkan.runtime.BackendStrategyBundle;
import dev.voxelc.core.vulkan.runtime.DeferredCloseQueue;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.core.vulkan.runtime.VulkanBindlessDescriptorSet;
import dev.voxelc.core.vulkan.runtime.VulkanComputePipelineSet;
import dev.voxelc.core.vulkan.runtime.VulkanDynamicQuadRing;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns and manages the lifecycle of persistent Vulkan/VMA GPU resources for {@link VoxelCGpuBridge}:
 * {@link VmaVulkanRuntime}, {@link VmaRegionArena}, {@link VulkanDynamicQuadRing},
 * {@link VulkanBindlessDescriptorSet}, {@link VulkanComputePipelineSet}, and
 * {@link RenderpearlResolveBridge}.
 */
final class GpuBridgeResources implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());

    private final DeferredCloseQueue<VulkanComputePipelineSet> retiredPipelines =
            new DeferredCloseQueue<>(3);

    VmaVulkanRuntime runtime;
    VmaRegionArena arena;
    VulkanDynamicQuadRing dynamicQuadRing;
    VulkanBindlessDescriptorSet bindlessDescriptorSet;
    VulkanComputePipelineSet pipelines;
    RenderpearlResolveBridge resolveBridge;
    CompiledPipelineBundle activeBundle;
    BackendStrategyBundle activeStrategies = BackendStrategyBundle.BASELINE;
    int uploadedMaterialVersion = -1;
    boolean closed;

    void setDirectDepthStorageSupported(boolean supported) {
        if (resolveBridge != null) {
            resolveBridge.setDirectDepthStorageSupported(supported);
        }
    }

    long bindlessLayoutHandle() {
        return bindlessDescriptorSet != null ? bindlessDescriptorSet.descriptorSetLayout() : 0L;
    }

    void ensureReady(
            VkDevice device,
            CompiledPipelineBundle bundle,
            TerrainConfig config,
            VoxelCRegistrySync registrySync,
            VoxelCGpuTelemetry gpuTelemetry,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize,
            boolean bindlessTexturesEnabled,
            long frameIndex,
            ShaderArtifactCache artifactCache,
            String pipelineCacheKey
    ) {
        Objects.requireNonNull(device, "device");
        Objects.requireNonNull(bundle, "bundle");
        Objects.requireNonNull(config, "config");
        if (closed) {
            return;
        }

        if (runtime == null) {
            runtime = new VmaVulkanRuntime(device);
            arena = new VmaRegionArena(
                    runtime, config.quadArenaCapacitySlots(), config.maxResidentSections());
            dynamicQuadRing = new VulkanDynamicQuadRing(
                    runtime, VoxelCRegistrySync.DEFAULT_DYNAMIC_CAPACITY_QUADS);
            registrySync.attachDynamicBackend(dynamicQuadRing);
            if (bindlessTexturesEnabled) {
                try {
                    bindlessDescriptorSet = new VulkanBindlessDescriptorSet(device);
                    registrySync.attachBindlessBackend(bindlessDescriptorSet);
                } catch (RuntimeException ex) {
                    LOGGER.warn("VoxelC bindless set=1 allocation failed; Stream 2 will fall back to slot 0 atlas.", ex);
                    bindlessDescriptorSet = null;
                    registrySync.attachBindlessBackend(null);
                }
            }
            uploadBaselineMaterialTable(runtime);
            gpuTelemetry.ensureReady(runtime);
            resolveBridge = new RenderpearlResolveBridge();
            LOGGER.info(
                    "VoxelC initialized VmaVulkanRuntime, 9-pool VmaRegionArena (quadCap={}, maxSections={}), Stream 2 ring ({} quads), bindless={}.",
                    config.quadArenaCapacitySlots(),
                    config.maxResidentSections(),
                    VoxelCRegistrySync.DEFAULT_DYNAMIC_CAPACITY_QUADS,
                    bindlessDescriptorSet != null
            );
        }

        if (pipelines == null || activeBundle != bundle) {
            VulkanComputePipelineSet oldPipelines = pipelines;
            long bindlessLayout = bindlessLayoutHandle();
            VulkanComputePipelineSet prebuilt = bundle.takePrebuiltCompute(
                    bindlessLayout, subgroupSizeControlEnabled, minSubgroupSize, maxSubgroupSize);
            pipelines = prebuilt != null
                    ? prebuilt
                    : new VulkanComputePipelineSet(
                            device,
                            bundle.computeSpirv(),
                            bindlessLayout,
                            subgroupSizeControlEnabled,
                            minSubgroupSize,
                            maxSubgroupSize,
                            artifactCache,
                            pipelineCacheKey,
                            bundle.specializationConstants());
            if (prebuilt == null) {
                bundle.closeUnusedPrebuilt();
            }
            if (oldPipelines != null) {
                retiredPipelines.retire(oldPipelines, frameIndex);
            }
            resolveBridge.ensurePipelines(
                    bundle.resolveVertGlsl(),
                    bundle.resolveFragNoDepthGlsl(),
                    bundle.resolveFragDepthGlsl(),
                    bundle.resolveFragDiffGlsl());
            activeBundle = bundle;
            activeStrategies = BackendStrategyBundle.assemble(bundle.backendProfile());
            LOGGER.info("VoxelC {} VulkanComputePipelineSet (11 passes, bindlessSet1={}) & Renderpearl resolve pipelines.",
                    prebuilt != null ? "swapped pre-built" : "built",
                    bindlessLayout != 0L);
        }
        retiredPipelines.drainExpired(frameIndex);
    }

    void syncMaterials(VoxelCRegistrySync registrySync) {
        BlockMaterialRegistry registry = BlockMaterialRegistry.shared();
        int currentVersion = registry.version();
        if (runtime != null && currentVersion != uploadedMaterialVersion) {
            registry.uploadTo(runtime);
            uploadedMaterialVersion = currentVersion;
        }
        if (runtime != null) {
            registrySync.syncCutoutAlphaMasks(runtime);
            ByteBuffer animBuf = registrySync.packDynamicAnimFrames();
            if (animBuf.remaining() > 0) {
                runtime.writePool(ArenaPoolId.DYNAMIC_ANIM_FRAME, 0L, animBuf);
            }
        }
    }

    static void uploadBaselineMaterialTable(ArenaPoolBackend backend) {
        Objects.requireNonNull(backend, "backend");
        BlockMaterialRegistry.shared().uploadTo(backend);
    }

    void closeAll(VoxelCRegistrySync registrySync, VoxelCGpuTelemetry gpuTelemetry) {
        if (!closed) {
            closed = true;
            gpuTelemetry.close();
            if (resolveBridge != null) {
                resolveBridge.close();
                resolveBridge = null;
            }
            if (pipelines != null) {
                pipelines.close();
                pipelines = null;
            }
            retiredPipelines.close();
            registrySync.attachBindlessBackend(null);
            if (bindlessDescriptorSet != null) {
                bindlessDescriptorSet.close();
                bindlessDescriptorSet = null;
            }
            if (dynamicQuadRing != null) {
                dynamicQuadRing.close();
                dynamicQuadRing = null;
            }
            if (arena != null) {
                arena.close();
                arena = null;
            }
            if (runtime != null) {
                runtime.close();
                runtime = null;
            }
        }
    }

    @Override
    public void close() {
        closed = true;
    }
}
