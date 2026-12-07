package dev.voxelc.api;

import java.util.Objects;

/**
 * Immutable snapshot of probed GPU hardware capabilities and adaptive solver tuning parameters.
 *
 * @param gpuName                  reported Vulkan physical device name
 * @param vendorId                 PCI vendor identifier
 * @param architectureTier         classified architecture tier (e.g. {@code IMR_DISCRETE}, {@code TBDR}, {@code OTHER})
 * @param vulkanApiVersion         formatted Vulkan API version string
 * @param computeUnits             probed compute unit / SM count (0 if unknown)
 * @param subgroupSize             default hardware subgroup size
 * @param maxSharedMemoryBytes     maximum compute shared memory size in bytes
 * @param dedicatedVramBytes       dedicated device-local memory budget in bytes
 * @param shaderBufferInt64Atomics whether mandatory 64-bit buffer atomics are enabled
 * @param shaderSharedInt64Atomics whether optional 64-bit shared-memory atomics are enabled
 * @param bindlessTextures         whether Vulkan 1.2 bindless descriptor indexing is enabled
 * @param subgroupSizeControl      whether subgroup size control is enabled
 * @param samplerFilterMinmax      whether Vulkan 1.2 {@code samplerFilterMinmax} reduction is enabled
 * @param hasPackedDp4a            whether hardware-accelerated 4x8-bit packed DP4A is enabled
 * @param microMaxPixels           adaptive opaque Nanite micro-quad pixel area threshold
 * @param microCutoutMaxPixels     adaptive cutout Nanite micro-quad pixel area threshold
 * @param heavyTileChunkQuads      adaptive heavy-tile split chunk size
 * @param rasterBatchSize          adaptive Larrabee shared-memory batch size
 * @param translucentBatchSize     adaptive translucent K-buffer batch size
 */
public record HardwareSnapshot(
        String gpuName,
        int vendorId,
        String architectureTier,
        String vulkanApiVersion,
        int computeUnits,
        int subgroupSize,
        int maxSharedMemoryBytes,
        long dedicatedVramBytes,
        boolean shaderBufferInt64Atomics,
        boolean shaderSharedInt64Atomics,
        boolean bindlessTextures,
        boolean subgroupSizeControl,
        boolean samplerFilterMinmax,
        boolean hasPackedDp4a,
        int microMaxPixels,
        int microCutoutMaxPixels,
        int heavyTileChunkQuads,
        int rasterBatchSize,
        int translucentBatchSize
) {

    /**
     * Fallback snapshot used before Vulkan hardware probing completes.
     */
    public static final HardwareSnapshot UNKNOWN = new HardwareSnapshot(
            "unknown",
            0,
            "OTHER",
            "0.0.0",
            0,
            32,
            0,
            0L,
            false,
            false,
            false,
            false,
            false,
            false,
            16,
            8,
            256,
            8,
            4
    );

    public HardwareSnapshot {
        Objects.requireNonNull(gpuName, "gpuName");
        Objects.requireNonNull(architectureTier, "architectureTier");
        Objects.requireNonNull(vulkanApiVersion, "vulkanApiVersion");
    }

    /**
     * Backward-compatible 18-argument constructor defaulting {@code hasPackedDp4a} to {@code false}.
     */
    public HardwareSnapshot(
            String gpuName,
            int vendorId,
            String architectureTier,
            String vulkanApiVersion,
            int computeUnits,
            int subgroupSize,
            int maxSharedMemoryBytes,
            long dedicatedVramBytes,
            boolean shaderBufferInt64Atomics,
            boolean shaderSharedInt64Atomics,
            boolean bindlessTextures,
            boolean subgroupSizeControl,
            boolean samplerFilterMinmax,
            int microMaxPixels,
            int microCutoutMaxPixels,
            int heavyTileChunkQuads,
            int rasterBatchSize,
            int translucentBatchSize
    ) {
        this(
                gpuName,
                vendorId,
                architectureTier,
                vulkanApiVersion,
                computeUnits,
                subgroupSize,
                maxSharedMemoryBytes,
                dedicatedVramBytes,
                shaderBufferInt64Atomics,
                shaderSharedInt64Atomics,
                bindlessTextures,
                subgroupSizeControl,
                samplerFilterMinmax,
                false,
                microMaxPixels,
                microCutoutMaxPixels,
                heavyTileChunkQuads,
                rasterBatchSize,
                translucentBatchSize
        );
    }

    /**
     * Backward-compatible 17-argument constructor defaulting {@code samplerFilterMinmax} and
     * {@code hasPackedDp4a} to {@code false}.
     */
    public HardwareSnapshot(
            String gpuName,
            int vendorId,
            String architectureTier,
            String vulkanApiVersion,
            int computeUnits,
            int subgroupSize,
            int maxSharedMemoryBytes,
            long dedicatedVramBytes,
            boolean shaderBufferInt64Atomics,
            boolean shaderSharedInt64Atomics,
            boolean bindlessTextures,
            boolean subgroupSizeControl,
            int microMaxPixels,
            int microCutoutMaxPixels,
            int heavyTileChunkQuads,
            int rasterBatchSize,
            int translucentBatchSize
    ) {
        this(
                gpuName,
                vendorId,
                architectureTier,
                vulkanApiVersion,
                computeUnits,
                subgroupSize,
                maxSharedMemoryBytes,
                dedicatedVramBytes,
                shaderBufferInt64Atomics,
                shaderSharedInt64Atomics,
                bindlessTextures,
                subgroupSizeControl,
                false,
                false,
                microMaxPixels,
                microCutoutMaxPixels,
                heavyTileChunkQuads,
                rasterBatchSize,
                translucentBatchSize
        );
    }

    /** Returns a copy of this snapshot with {@code hasPackedDp4a} updated. */
    public HardwareSnapshot withHasPackedDp4a(boolean enabled) {
        if (this.hasPackedDp4a == enabled) {
            return this;
        }
        return new HardwareSnapshot(
                gpuName, vendorId, architectureTier, vulkanApiVersion,
                computeUnits, subgroupSize, maxSharedMemoryBytes, dedicatedVramBytes,
                shaderBufferInt64Atomics, shaderSharedInt64Atomics, bindlessTextures,
                subgroupSizeControl, samplerFilterMinmax, enabled,
                microMaxPixels, microCutoutMaxPixels, heavyTileChunkQuads,
                rasterBatchSize, translucentBatchSize
        );
    }
}
