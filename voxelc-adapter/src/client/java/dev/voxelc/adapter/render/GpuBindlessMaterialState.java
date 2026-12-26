package dev.voxelc.adapter.render;

import dev.voxelc.adapter.texture.TierATextureCoordinator;
import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.material.GpuTextureFormatNegotiator;
import dev.voxelc.core.material.TierATextureArrayPoolManager;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.core.vulkan.runtime.VulkanBindlessDescriptorSet;
import dev.voxelc.core.vulkan.runtime.VulkanDynamicQuadRing;
import dev.voxelc.core.vulkan.runtime.VulkanTierAArrayBackend;
import dev.voxelc.lod.LodParameterSolver;
import java.util.Map;
import java.util.Objects;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns GPU-side Stream 2 dynamic quad ring, Set 2 bindless descriptor ring, Tier A texture array
 * pool backend, and material/macro-mask/animation pool synchronization extracted from {@link
 * GpuRenderSession}.
 */
public final class GpuBindlessMaterialState implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());

    private final ResourcePackAssetContext assetContext;
    private final VoxelCRegistrySync registrySync = new VoxelCRegistrySync();

    private VulkanDynamicQuadRing dynamicQuadRing;
    private VulkanBindlessDescriptorSet bindlessDescriptorSet;
    private VulkanTierAArrayBackend tierABackend;
    private TierATextureArrayPoolManager tierAPoolManager;
    private TierATextureCoordinator tierATextureCoordinator;
    private int uploadedMaterialVersion = -1;
    private boolean closed;

    public GpuBindlessMaterialState(ResourcePackAssetContext assetContext) {
        this.assetContext = Objects.requireNonNull(assetContext, "assetContext");
    }

    /** Attaches the runtime-owned {@link TierATextureCoordinator} for Tier A pool wiring. */
    public void setTierATextureCoordinator(TierATextureCoordinator coordinator) {
        this.tierATextureCoordinator = coordinator;
    }

    /** Returns the registry synchronization facade owned by this GPU state. */
    public VoxelCRegistrySync registrySync() {
        return registrySync;
    }

    /** Returns the active bindless {@code set=2} descriptor set layout handle, or {@code 0L}. */
    public long bindlessLayoutHandle() {
        return bindlessDescriptorSet != null ? bindlessDescriptorSet.descriptorSetLayout() : 0L;
    }

    /** Returns {@code true} if the bindless {@code set=2} descriptor set was initialized. */
    public boolean isBindlessReady() {
        return bindlessDescriptorSet != null;
    }

    /**
     * Initializes Stream 2 ring, Set 2 bindless ring, Tier A pool backend, and baseline materials.
     */
    void initialize(
            VkDevice device,
            VmaVulkanRuntime runtime,
            boolean bindlessTexturesEnabled,
            boolean samplerAnisotropyEnabled,
            ConfigTable config,
            GpuTextureFormatNegotiator.CompressionCapabilities compressionCapabilities) {
        Objects.requireNonNull(device, "device");
        Objects.requireNonNull(runtime, "runtime");
        if (closed || dynamicQuadRing != null) {
            return;
        }
        dynamicQuadRing =
                new VulkanDynamicQuadRing(
                        runtime, VoxelCRegistrySync.DEFAULT_DYNAMIC_CAPACITY_QUADS);
        registrySync.attachDynamicBackend(dynamicQuadRing);
        if (bindlessTexturesEnabled) {
            try {
                bindlessDescriptorSet = new VulkanBindlessDescriptorSet(device);
                registrySync.attachBindlessBackend(bindlessDescriptorSet);
                tierABackend = new VulkanTierAArrayBackend(runtime, samplerAnisotropyEnabled);
                if (config != null) {
                    tierABackend.configureSampler(
                            LodParameterSolver.solveSamplerMipLodBias(config),
                            LodParameterSolver.solveSamplerMaxAnisotropy(config));
                }
                tierAPoolManager =
                        new TierATextureArrayPoolManager(
                                registrySync.bindlessTextureRegistry(), tierABackend);
                if (tierATextureCoordinator != null) {
                    GpuTextureFormatNegotiator.CompressionCapabilities effectiveCaps =
                            compressionCapabilities != null
                                    ? compressionCapabilities
                                    : GpuTextureFormatNegotiator.CompressionCapabilities
                                            .UNCOMPRESSED;
                    tierATextureCoordinator.attachGpuBackend(
                            tierAPoolManager,
                            tierABackend::enqueueLayerMipUpload,
                            new GpuTextureFormatNegotiator(effectiveCaps));
                }
            } catch (RuntimeException ex) {
                LOGGER.warn(
                        "VoxelC bindless set=2 / Tier A pool init failed; falling back to slot 0 atlas.",
                        ex);
                if (tierABackend != null) {
                    tierABackend.close();
                    tierABackend = null;
                }
                tierAPoolManager = null;
                bindlessDescriptorSet = null;
                registrySync.attachBindlessBackend(null);
            }
        }
        uploadBaselineMaterialTable(runtime, assetContext.blockMaterials());
        uploadedMaterialVersion = assetContext.blockMaterials().version();
    }

    /**
     * Refreshes live Tier A {@code VkSampler} handles when sampler LOD/anisotropy config changes.
     */
    void onConfigChanged(ConfigTable config, long frameIndex) {
        if (closed || config == null || tierABackend == null) {
            return;
        }
        boolean changed =
                tierABackend.configureSampler(
                        LodParameterSolver.solveSamplerMipLodBias(config),
                        LodParameterSolver.solveSamplerMaxAnisotropy(config));
        if (changed && tierAPoolManager != null) {
            int refreshed = tierAPoolManager.refreshAllPoolSamplers(frameIndex);
            if (refreshed > 0) {
                LOGGER.info(
                        "VoxelC refreshed {} Tier A pool samplers (mipLodBias={}, maxAnisotropy={}).",
                        refreshed,
                        LodParameterSolver.solveSamplerMipLodBias(config),
                        LodParameterSolver.solveSamplerMaxAnisotropy(config));
            }
        }
    }

    /** Uploads updated material tables, macro masks, and dynamic animation frames when dirty. */
    void syncMaterials(VmaVulkanRuntime runtime) {
        BlockMaterialRegistry registry = assetContext.blockMaterials();
        int currentVersion = registry.version();
        if (runtime != null && currentVersion != uploadedMaterialVersion) {
            registry.uploadTo(runtime);
            uploadedMaterialVersion = currentVersion;
        }
        if (runtime != null) {
            registrySync.syncMacroMasks(runtime);
            registrySync.syncDynamicAnimFrames(runtime);
        }
    }

    void syncAtlasAndReclaim(long frameIndex, long atlasView, long atlasSampler) {
        registrySync.syncBlockAtlasPin(frameIndex, atlasView, atlasSampler);
        registrySync.reclaimRetiredBindlessSlots(frameIndex);
    }

    int prepareWorldFrameDynamicQuads(long frameIndex) {
        return prepareFrameDynamicQuads(frameIndex, registrySync, dynamicQuadRing);
    }

    long dynamicBufferHandle() {
        return dynamicQuadRing != null ? dynamicQuadRing.activeDeviceBufferHandle() : 0L;
    }

    long bindlessSetHandleForFrame(long frameIndex) {
        return bindlessDescriptorSet != null
                ? bindlessDescriptorSet.descriptorSetHandleForFrame(frameIndex)
                : 0L;
    }

    long syncBindlessForFrame(long frameIndex) {
        return bindlessDescriptorSet != null ? bindlessDescriptorSet.syncForFrame(frameIndex) : 0L;
    }

    void flushPendingTransfers(VkCommandBuffer cmd, long frameIndex, int dynamicQuadCount) {
        if (dynamicQuadRing != null && dynamicQuadCount > 0) {
            dynamicQuadRing.flushPendingCopy(cmd);
        }
        if (tierABackend != null) {
            tierABackend.flushPendingOperations(cmd, frameIndex);
        }
        if (bindlessDescriptorSet != null) {
            bindlessDescriptorSet.syncForFrame(frameIndex);
        }
    }

    void flushDynamicCopyOnly(VkCommandBuffer cmd) {
        if (dynamicQuadRing != null) {
            dynamicQuadRing.flushPendingCopy(cmd);
        }
    }

    void invalidateUploadedMaterialVersion() {
        uploadedMaterialVersion = -1;
    }

    /**
     * Returns a point-in-time {@code poolId -> [width, height, mipLevels]} snapshot for active Tier
     * A color pools.
     */
    public Map<Integer, int[]> snapshotTierAColorPoolDimensions() {
        TierATextureArrayPoolManager mgr = this.tierAPoolManager;
        return mgr != null
                ? mgr.snapshotPoolDimensions(TierATextureArrayPoolManager.PoolKind.COLOR)
                : Map.of();
    }

    static int prepareFrameDynamicQuads(
            long frameIndex,
            VoxelCRegistrySync registrySync,
            DynamicQuadRingBuffer.DynamicQuadRingBackend dynamicQuadRing) {
        if (registrySync.hasUploadedDynamicFrame(frameIndex)) {
            return registrySync.lastDynamicQuadCount();
        }
        if (dynamicQuadRing != null) {
            dynamicQuadRing.beginFrame(frameIndex);
        }
        registrySync.resetDynamicQuadRing();
        return 0;
    }

    static void uploadBaselineMaterialTable(
            ArenaPoolBackend backend, BlockMaterialRegistry materials) {
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(materials, "materials");
        materials.uploadTo(backend);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (tierATextureCoordinator != null) {
            tierATextureCoordinator.detachGpuBackend();
        }
        if (tierABackend != null) {
            tierABackend.close();
            tierABackend = null;
        }
        tierAPoolManager = null;
        registrySync.attachBindlessBackend(null);
        if (bindlessDescriptorSet != null) {
            bindlessDescriptorSet.close();
            bindlessDescriptorSet = null;
        }
        if (dynamicQuadRing != null) {
            dynamicQuadRing.close();
            dynamicQuadRing = null;
        }
    }
}
