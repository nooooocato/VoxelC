package dev.voxelc.core.hardware;

import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.core.layout.FrameUniformsLayout;

import java.util.Objects;
import java.util.Optional;

/**
 * Solves architecture-specific Nanite micro-quad, split heavy-tile, shared-memory batch, and VRAM
 * residency parameters from probed Vulkan and OpenCL hardware descriptors (Spec Section 4.1).
 */
public final class AdaptiveParameterSolver {

    private static final int SHARED_MEM_32K = 32 * 1024;
    private static final int SHARED_MEM_48K = 48 * 1024;
    private static final int SHARED_MEM_64K = 64 * 1024;
    private static final long VRAM_8_GIB = 8L << 30;
    private static final long VRAM_4_GIB = 4L << 30;

    private AdaptiveParameterSolver() {
    }

    /**
     * Immutable solved parameter profile consumed by shader macro generation and {@code TerrainConfig}.
     *
     * @param architectureTier              classified GPU tier
     * @param tileWidth                     locked tile width (always 32)
     * @param tileHeight                    locked tile height (always 32)
     * @param subTileCount                  locked sub-tile count (always 1)
     * @param microMaxPixels                opaque Nanite micro-quad pixel-area threshold
     * @param microCutoutMaxPixels          cutout Nanite micro-quad pixel-area threshold
     * @param heavyTileChunkQuads           heavy-tile split threshold for {@code TileWorkItem} chunking
     * @param rasterBatchSize               Larrabee shared-memory batch size ({@code 8}, {@code 12}, or {@code 16})
     * @param translucentBatchSize          translucent K-buffer batch size ({@code 4} or {@code 8})
     * @param useSharedInt64Atomics         whether {@code USE_SHARED_INT64_ATOMICS=1} is enabled
     * @param quadArenaCapacitySlots        VRAM-safe Stream 0 quad arena capacity
     * @param maxSetupQuads                 VRAM-safe setup quad ceiling ({@code <= 4_194_304})
     * @param maxResidentSections           VRAM-safe resident section cap ({@code <= 16_384})
     * @param maxFrustumDistance            recommended frustum distance in chunks
     * @param outOfFrustumRetentionDistance recommended out-of-frustum retention distance in chunks
     * @param computeUnits                  resolved compute unit count
     */
    public record SolvedParameters(
            GpuArchitectureTier architectureTier,
            int tileWidth,
            int tileHeight,
            int subTileCount,
            int microMaxPixels,
            int microCutoutMaxPixels,
            int heavyTileChunkQuads,
            int rasterBatchSize,
            int translucentBatchSize,
            boolean useSharedInt64Atomics,
            int quadArenaCapacitySlots,
            int maxSetupQuads,
            int maxResidentSections,
            int maxFrustumDistance,
            int outOfFrustumRetentionDistance,
            int computeUnits
    ) {
        public SolvedParameters {
            Objects.requireNonNull(architectureTier, "architectureTier");
        }

        /**
         * Builds an immutable {@link HardwareSnapshot} suitable for {@code voxelc-api} telemetry.
         *
         * @param vkDevice source Vulkan physical device descriptor
         * @return API hardware snapshot
         */
        public HardwareSnapshot toHardwareSnapshot(VulkanPhysicalDeviceInfo vkDevice) {
            Objects.requireNonNull(vkDevice, "vkDevice");
            return new HardwareSnapshot(
                    vkDevice.deviceName(),
                    vkDevice.vendorId(),
                    architectureTier.name(),
                    VulkanPhysicalDeviceProber.formatApiVersion(vkDevice.apiVersion()),
                    computeUnits,
                    vkDevice.subgroupSize(),
                    vkDevice.maxComputeSharedMemorySize(),
                    vkDevice.dedicatedVramBytes(),
                    vkDevice.shaderBufferInt64Atomics(),
                    useSharedInt64Atomics,
                    vkDevice.bindlessTextures(),
                    vkDevice.subgroupSizeControl(),
                    microMaxPixels,
                    microCutoutMaxPixels,
                    heavyTileChunkQuads,
                    rasterBatchSize,
                    translucentBatchSize
            );
        }
    }

    /**
     * Solves adaptive runtime and shader parameters for the given Vulkan device and optional OpenCL match.
     *
     * @param vkDevice        probed Vulkan physical device
     * @param matchedOpenCl   optional matched OpenCL GPU device
     * @return solved parameters
     */
    public static SolvedParameters solve(
            VulkanPhysicalDeviceInfo vkDevice,
            Optional<OpenClDeviceInfo> matchedOpenCl
    ) {
        Objects.requireNonNull(vkDevice, "vkDevice");
        Objects.requireNonNull(matchedOpenCl, "matchedOpenCl");

        GpuArchitectureTier tier = GpuArchitectureTier.classify(
                vkDevice.vendorId(),
                vkDevice.deviceType(),
                vkDevice.deviceName()
        );
        int computeUnits = matchedOpenCl
                .map(OpenClDeviceInfo::computeUnits)
                .filter(cu -> cu > 0)
                .orElse(Math.max(0, vkDevice.amdComputeUnits()));

        int sharedMem = vkDevice.maxComputeSharedMemorySize();

        int microMaxPixels;
        int microCutoutMaxPixels;
        int heavyTileChunkQuads;
        if (tier == GpuArchitectureTier.TBDR) {
            microMaxPixels = computeUnits >= 12 ? 8 : 4;
            microCutoutMaxPixels = 4;
            heavyTileChunkQuads = 128;
        } else {
            microMaxPixels = 16;
            microCutoutMaxPixels = 8;
            heavyTileChunkQuads = 256;
        }

        int rasterBatchSize;
        if (tier == GpuArchitectureTier.TBDR || sharedMem <= SHARED_MEM_32K) {
            rasterBatchSize = 8;
        } else if (sharedMem >= SHARED_MEM_64K && computeUnits >= 48) {
            rasterBatchSize = 16;
        } else {
            rasterBatchSize = 12;
        }

        int translucentBatchSize = sharedMem >= SHARED_MEM_48K ? 8 : 4;
        boolean useSharedInt64Atomics = vkDevice.shaderSharedInt64Atomics();

        long vram = vkDevice.dedicatedVramBytes();
        int quadArenaCapacity;
        int maxSetupQuads;
        int maxResidentSections;
        int maxFrustumDist;
        int retentionDist;
        if (tier == GpuArchitectureTier.TBDR || (vram > 0L && vram < VRAM_4_GIB)) {
            quadArenaCapacity = 1_048_576;
            maxSetupQuads = 524_288;
            maxResidentSections = 4_096;
            maxFrustumDist = 16;
            retentionDist = 8;
        } else if (vram >= VRAM_8_GIB) {
            quadArenaCapacity = 4_194_304;
            maxSetupQuads = 2_097_152;
            maxResidentSections = FrameUniformsLayout.MAX_RESIDENT_SECTIONS;
            maxFrustumDist = 32;
            retentionDist = 16;
        } else {
            quadArenaCapacity = 2_097_152;
            maxSetupQuads = 1_048_576;
            maxResidentSections = 8_192;
            maxFrustumDist = 24;
            retentionDist = 12;
        }

        maxSetupQuads = Math.min(maxSetupQuads, FrameUniformsLayout.MAX_RASTER_QUADS);
        maxResidentSections = Math.min(maxResidentSections, FrameUniformsLayout.MAX_RESIDENT_SECTIONS);

        return new SolvedParameters(
                tier,
                FrameUniformsLayout.TILE_SIZE,
                FrameUniformsLayout.TILE_SIZE,
                1,
                microMaxPixels,
                microCutoutMaxPixels,
                heavyTileChunkQuads,
                rasterBatchSize,
                translucentBatchSize,
                useSharedInt64Atomics,
                quadArenaCapacity,
                maxSetupQuads,
                maxResidentSections,
                maxFrustumDist,
                retentionDist,
                computeUnits
        );
    }
}
