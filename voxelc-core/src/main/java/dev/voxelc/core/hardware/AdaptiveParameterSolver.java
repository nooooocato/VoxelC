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
    private static final long VRAM_7_GIB = 7L << 30;
    private static final long VRAM_4_GIB = 4L << 30;

    /** Minimum dynamically solved heavy-tile split chunk size. */
    public static final int MIN_DYNAMIC_HEAVY_TILE_CHUNK_QUADS = 64;

    /** Maximum dynamically solved heavy-tile split chunk size. */
    public static final int MAX_DYNAMIC_HEAVY_TILE_CHUNK_QUADS = 512;

    private AdaptiveParameterSolver() {
    }

    /**
     * Deterministically solves the per-frame heavy-tile split chunk size before rendering based on
     * viewport resolution, aspect ratio, and GPU compute-unit count (zero frame-time feedback noise).
     *
     * <p>Small viewports produce fewer 32x32 tiles and benefit from finer heavy-tile splitting to
     * saturate all GPU compute units; high-resolution viewports already saturate all CUs and use
     * larger chunks to minimize work-list and atomic writeout overhead.
     *
     * @param baseChunkQuads hardware-solved baseline chunk size (e.g. {@code 128} or {@code 256})
     * @param viewportWidth  active viewport width in pixels ({@code >= 1})
     * @param viewportHeight active viewport height in pixels ({@code >= 1})
     * @param computeUnits   GPU compute unit / SM count ({@code >= 1})
     * @return clamped heavy-tile chunk threshold in {@code [64, 512]}
     */
    public static int solveDynamicHeavyTileChunkQuads(
            int baseChunkQuads,
            int viewportWidth,
            int viewportHeight,
            int computeUnits
    ) {
        int base = Math.clamp(
                baseChunkQuads > 0 ? baseChunkQuads : 256,
                MIN_DYNAMIC_HEAVY_TILE_CHUNK_QUADS,
                MAX_DYNAMIC_HEAVY_TILE_CHUNK_QUADS);
        int w = Math.max(1, viewportWidth);
        int h = Math.max(1, viewportHeight);
        int cus = Math.max(1, computeUnits);

        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        double totalTiles = (double) tilesX * tilesY;
        double aspect = Math.max(w, h) / (double) Math.min(w, h);
        // Ultrawide/tall viewports concentrate horizon geometry into fewer tile rows/columns.
        double effectiveTiles = aspect >= 2.0 ? totalTiles * 0.85 : totalTiles;
        double saturationTiles = cus * 64.0;

        int solved;
        if (effectiveTiles < saturationTiles * 0.5) {
            solved = base / 4;
        } else if (effectiveTiles < saturationTiles) {
            solved = base / 2;
        } else if (effectiveTiles >= saturationTiles * 3.0) {
            solved = base * 2;
        } else {
            solved = base;
        }
        return Math.clamp(solved, MIN_DYNAMIC_HEAVY_TILE_CHUNK_QUADS, MAX_DYNAMIC_HEAVY_TILE_CHUNK_QUADS);
    }

    /**
     * Returns whether {@code fast_half} ({@code USE_FAST_HALF=1}) should map to {@code half}
     * rather than {@code float}. Pascal (SM 6.x) GPUs suffer a 1:64 FP16 throughput penalty and
     * must stay on {@code float}, whereas Turing+/RDNA/Arc/TBDR GPUs with {@code shaderFloat16}
     * benefit from {@code half} in color/AO/fog blending paths.
     *
     * @param vkDevice      probed Vulkan physical device descriptor
     * @param shaderFloat16 whether Vulkan 1.2 {@code shaderFloat16} is supported
     * @return {@code true} when {@code fast_half} should resolve to {@code half}
     */
    public static boolean supportsFastHalf(VulkanPhysicalDeviceInfo vkDevice, boolean shaderFloat16) {
        if (vkDevice == null || !shaderFloat16) {
            return false;
        }
        GpuArchitectureTier tier = GpuArchitectureTier.classify(
                vkDevice.vendorId(), vkDevice.deviceType(), vkDevice.deviceName());
        return GpuProfileRegistry.loadDefault()
                .resolve(tier, vkDevice.vendorId(), vkDevice.deviceName())
                .fastHalfEnabled();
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
                    vkDevice.samplerFilterMinmax(),
                    microMaxPixels,
                    microCutoutMaxPixels,
                    heavyTileChunkQuads,
                    rasterBatchSize,
                    translucentBatchSize
            );
        }
    }

    /**
     * Solves resolution-aware opaque and cutout micro-quad pixel thresholds from the cascaded
     * {@link GpuProfileRegistry} for an already-probed hardware snapshot.
     *
     * @param tierName       architecture tier name (e.g. {@code "IMR_DISCRETE"}, {@code "TBDR"})
     * @param vendorId       PCI vendor ID
     * @param deviceName     GPU device name
     * @param computeUnits   GPU compute unit count
     * @param viewportWidth  active viewport width in pixels
     * @param viewportHeight active viewport height in pixels
     * @return two-element array {@code [microMaxPixels, microCutoutMaxPixels]}
     */
    public static int[] solveMicroThresholds(
            String tierName,
            int vendorId,
            String deviceName,
            int computeUnits,
            int viewportWidth,
            int viewportHeight
    ) {
        GpuArchitectureTier tier;
        try {
            tier = tierName != null ? GpuArchitectureTier.valueOf(tierName) : GpuArchitectureTier.IMR_DISCRETE;
        } catch (IllegalArgumentException _) {
            tier = GpuArchitectureTier.IMR_DISCRETE;
        }
        GpuProfileRegistry.GpuProfile profile = GpuProfileRegistry.loadDefault()
                .resolve(tier, vendorId, deviceName);
        if (viewportWidth <= 0 || viewportHeight <= 0) {
            return new int[] {
                    tier == GpuArchitectureTier.TBDR ? (computeUnits >= 12 ? 8 : 4) : 16,
                    tier == GpuArchitectureTier.TBDR ? 4 : 8
            };
        }
        return new int[] {
                profile.solveMicroMaxPixels(viewportWidth, viewportHeight, computeUnits, tier),
                profile.solveMicroCutoutMaxPixels(viewportWidth, viewportHeight)
        };
    }

    /**
     * Solves adaptive runtime and shader parameters for the given Vulkan device and optional OpenCL match,
     * using legacy pre-viewport micro-quad thresholds.
     *
     * @param vkDevice      probed Vulkan physical device
     * @param matchedOpenCl optional matched OpenCL GPU device
     * @return solved parameters
     */
    public static SolvedParameters solve(
            VulkanPhysicalDeviceInfo vkDevice,
            Optional<OpenClDeviceInfo> matchedOpenCl
    ) {
        return solve(vkDevice, matchedOpenCl, 0, 0);
    }

    /**
     * Solves adaptive runtime and shader parameters for the given Vulkan device, optional OpenCL match,
     * and active viewport dimensions using the cascaded {@link GpuProfileRegistry}.
     *
     * @param vkDevice       probed Vulkan physical device
     * @param matchedOpenCl  optional matched OpenCL GPU device
     * @param viewportWidth  active viewport width in pixels ({@code <= 0} for legacy unscaled thresholds)
     * @param viewportHeight active viewport height in pixels ({@code <= 0} for legacy unscaled thresholds)
     * @return solved parameters
     */
    public static SolvedParameters solve(
            VulkanPhysicalDeviceInfo vkDevice,
            Optional<OpenClDeviceInfo> matchedOpenCl,
            int viewportWidth,
            int viewportHeight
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
        GpuProfileRegistry.GpuProfile profile = GpuProfileRegistry.loadDefault()
                .resolve(tier, vkDevice.vendorId(), vkDevice.deviceName());

        int microMaxPixels;
        int microCutoutMaxPixels;
        int heavyTileChunkQuads = profile.heavyTileChunkQuads();
        if (viewportWidth > 0 && viewportHeight > 0) {
            microMaxPixels = profile.solveMicroMaxPixels(viewportWidth, viewportHeight, computeUnits, tier);
            microCutoutMaxPixels = profile.solveMicroCutoutMaxPixels(viewportWidth, viewportHeight);
        } else if (tier == GpuArchitectureTier.TBDR) {
            microMaxPixels = computeUnits >= 12 ? 8 : 4;
            microCutoutMaxPixels = 4;
        } else {
            microMaxPixels = 16;
            microCutoutMaxPixels = 8;
        }

        int rasterBatchSize;
        if (tier == GpuArchitectureTier.TBDR || sharedMem <= SHARED_MEM_32K) {
            rasterBatchSize = 8;
        } else if (sharedMem >= SHARED_MEM_64K && computeUnits >= 48) {
            rasterBatchSize = 16;
        } else {
            rasterBatchSize = 12;
        }

        // 48 KiB/WG GPUs (e.g. Pascal 96 KiB/SM) fit batch=8 cleanly within <=12,288 B driver LDS
        // at 0 B LocalMem once g_TileDepth is register-cached and inactive Tier A arrays are DCE'd.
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
        } else if (vram >= VRAM_7_GIB) {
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

    public static int[] solveActiveMicroThresholds(HardwareSnapshot hw, int viewportWidth, int viewportHeight) {
        if (hw == null || hw == HardwareSnapshot.UNKNOWN) {
            return new int[] { 16, 8 };
        }
        return solveMicroThresholds(
                hw.architectureTier(), hw.vendorId(), hw.gpuName(),
                hw.computeUnits(), viewportWidth, viewportHeight);
    }

    public static int solveActiveHeavyTileChunkQuads(HardwareSnapshot hw, int viewportWidth, int viewportHeight) {
        int baseChunk = hw != null && hw.heavyTileChunkQuads() > 0 ? hw.heavyTileChunkQuads() : 256;
        int cus = hw != null && hw.computeUnits() > 0 ? hw.computeUnits() : 16;
        return solveDynamicHeavyTileChunkQuads(baseChunk, viewportWidth, viewportHeight, cus);
    }

    public static HardwareSnapshot resolveSnapshotForViewport(
            HardwareSnapshot baseHw, int viewportWidth, int viewportHeight) {
        if (baseHw == null || baseHw == HardwareSnapshot.UNKNOWN || viewportWidth <= 0 || viewportHeight <= 0) {
            return baseHw != null ? baseHw : HardwareSnapshot.UNKNOWN;
        }
        int[] micro = solveActiveMicroThresholds(baseHw, viewportWidth, viewportHeight);
        int activeChunk = solveActiveHeavyTileChunkQuads(baseHw, viewportWidth, viewportHeight);
        if (baseHw.microMaxPixels() == micro[0]
                && baseHw.microCutoutMaxPixels() == micro[1]
                && baseHw.heavyTileChunkQuads() == activeChunk) {
            return baseHw;
        }
        return new HardwareSnapshot(
                baseHw.gpuName(), baseHw.vendorId(), baseHw.architectureTier(),
                baseHw.vulkanApiVersion(), baseHw.computeUnits(), baseHw.subgroupSize(),
                baseHw.maxSharedMemoryBytes(), baseHw.dedicatedVramBytes(),
                baseHw.shaderBufferInt64Atomics(), baseHw.shaderSharedInt64Atomics(),
                baseHw.bindlessTextures(), baseHw.subgroupSizeControl(),
                baseHw.samplerFilterMinmax(),
                micro[0], micro[1], activeChunk,
                baseHw.rasterBatchSize(), baseHw.translucentBatchSize());
    }
}
