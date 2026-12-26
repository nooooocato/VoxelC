package dev.voxelc.core.hardware;

import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import java.util.Objects;

/**
 * Solves architecture-specific Nanite micro-quad, split heavy-tile, shared-memory batch, and VRAM
 * residency parameters from pure-Vulkan probed hardware descriptors (Spec Section 4.1).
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

    private AdaptiveParameterSolver() {}

    /**
     * Deterministically solves the per-frame heavy-tile split chunk size before rendering based on
     * viewport resolution, aspect ratio, and GPU compute-unit count (zero frame-time feedback
     * noise).
     *
     * @param baseChunkQuads hardware-solved baseline chunk size (e.g. {@code 128} or {@code 256})
     * @param viewportWidth active viewport width in pixels ({@code >= 1})
     * @param viewportHeight active viewport height in pixels ({@code >= 1})
     * @param computeUnits GPU compute unit / SM count ({@code >= 1})
     * @return clamped heavy-tile chunk threshold in {@code [64, 512]}
     */
    public static int solveDynamicHeavyTileChunkQuads(
            int baseChunkQuads, int viewportWidth, int viewportHeight, int computeUnits) {
        int base =
                Math.clamp(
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
        return Math.clamp(
                solved, MIN_DYNAMIC_HEAVY_TILE_CHUNK_QUADS, MAX_DYNAMIC_HEAVY_TILE_CHUNK_QUADS);
    }

    /**
     * Returns whether {@code fast_half} should map to {@code half} rather than {@code float}:
     * {@code shaderFloat16 && profile.fastHalfEnabled()}.
     *
     * @param vkDevice probed Vulkan physical device descriptor
     * @param shaderFloat16 whether Vulkan 1.2 {@code shaderFloat16} is supported
     * @return {@code true} when {@code fast_half} should resolve to {@code half}
     */
    public static boolean supportsFastHalf(
            VulkanPhysicalDeviceInfo vkDevice, boolean shaderFloat16) {
        if (vkDevice == null || !shaderFloat16) {
            return false;
        }
        GpuArchitectureTier tier =
                GpuArchitectureTier.classify(
                        vkDevice.vendorId(), vkDevice.deviceType(), vkDevice.deviceName());
        return GpuProfileRegistry.loadDefault()
                .resolve(tier, vkDevice.vendorId(), vkDevice.deviceId(), vkDevice.deviceName())
                .fastHalfEnabled();
    }

    /**
     * Immutable solved parameter profile consumed by shader macro generation and {@code
     * ConfigResolver}.
     *
     * @param architectureTier classified GPU tier
     * @param tileWidth locked tile width (always 32)
     * @param tileHeight locked tile height (always 32)
     * @param subTileCount locked sub-tile count (always 1)
     * @param microMaxPixels opaque Nanite micro-quad pixel-area threshold
     * @param microCutoutMaxPixels cutout Nanite micro-quad pixel-area threshold
     * @param heavyTileChunkQuads heavy-tile split threshold for {@code TileWorkItem} chunking
     * @param rasterBatchSize Larrabee shared-memory batch size ({@code 8}, {@code 12}, or {@code
     *     16})
     * @param translucentBatchSize translucent K-buffer batch size ({@code 4} or {@code 8})
     * @param shaderSharedInt64Atomics whether {@code shaderSharedInt64Atomics} is probed/supported
     * @param quadArenaCapacitySlots VRAM-safe Stream 0 quad arena capacity
     * @param maxSetupQuads VRAM-safe setup quad ceiling ({@code <= 4_194_304})
     * @param maxResidentSections VRAM-safe resident section cap ({@code <= 16_384})
     * @param maxFrustumDistance recommended frustum distance in chunks
     * @param outOfFrustumRetentionDistance recommended out-of-frustum retention distance in chunks
     * @param computeUnits resolved compute unit count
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
            boolean shaderSharedInt64Atomics,
            int quadArenaCapacitySlots,
            int maxSetupQuads,
            int maxResidentSections,
            int maxFrustumDistance,
            int outOfFrustumRetentionDistance,
            int computeUnits) {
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
                    shaderSharedInt64Atomics,
                    vkDevice.bindlessTextures(),
                    vkDevice.subgroupSizeControl(),
                    vkDevice.samplerFilterMinmax(),
                    vkDevice.hasPackedDp4a(),
                    microMaxPixels,
                    microCutoutMaxPixels,
                    heavyTileChunkQuads,
                    rasterBatchSize,
                    translucentBatchSize);
        }
    }

    /**
     * Solves resolution-aware opaque and cutout micro-quad pixel thresholds from the cascaded
     * {@link GpuProfileRegistry} for an already-probed hardware snapshot.
     *
     * @param tierName architecture tier name (e.g. {@code "IMR_DISCRETE"}, {@code "TBDR"})
     * @param vendorId PCI vendor ID
     * @param deviceName GPU device name
     * @param computeUnits GPU compute unit count
     * @param viewportWidth active viewport width in pixels
     * @param viewportHeight active viewport height in pixels
     * @return two-element array {@code [microMaxPixels, microCutoutMaxPixels]}
     */
    public static int[] solveMicroThresholds(
            String tierName,
            int vendorId,
            String deviceName,
            int computeUnits,
            int viewportWidth,
            int viewportHeight) {
        GpuArchitectureTier tier;
        try {
            tier =
                    tierName != null
                            ? GpuArchitectureTier.valueOf(tierName)
                            : GpuArchitectureTier.IMR_DISCRETE;
        } catch (IllegalArgumentException _) {
            tier = GpuArchitectureTier.IMR_DISCRETE;
        }
        GpuProfileRegistry.GpuProfile profile =
                GpuProfileRegistry.loadDefault().resolve(tier, vendorId, deviceName);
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
     * Solves adaptive runtime and shader parameters for the given Vulkan device using legacy
     * pre-viewport micro-quad thresholds.
     *
     * @param vkDevice probed Vulkan physical device
     * @return solved parameters
     */
    public static SolvedParameters solve(VulkanPhysicalDeviceInfo vkDevice) {
        return solve(vkDevice, 0, 0);
    }

    /**
     * Solves adaptive runtime and shader parameters for the given Vulkan device and active viewport
     * dimensions using the cascaded {@link GpuProfileRegistry}.
     *
     * @param vkDevice probed Vulkan physical device
     * @param viewportWidth active viewport width in pixels ({@code <= 0} for legacy unscaled
     *     thresholds)
     * @param viewportHeight active viewport height in pixels ({@code <= 0} for legacy unscaled
     *     thresholds)
     * @return solved parameters
     */
    public static SolvedParameters solve(
            VulkanPhysicalDeviceInfo vkDevice, int viewportWidth, int viewportHeight) {
        Objects.requireNonNull(vkDevice, "vkDevice");

        GpuArchitectureTier tier =
                GpuArchitectureTier.classify(
                        vkDevice.vendorId(), vkDevice.deviceType(), vkDevice.deviceName());
        GpuProfileRegistry.GpuProfile profile =
                GpuProfileRegistry.loadDefault()
                        .resolve(
                                tier,
                                vkDevice.vendorId(),
                                vkDevice.deviceId(),
                                vkDevice.deviceName());
        int computeUnits =
                vkDevice.computeUnits() > 0
                        ? vkDevice.computeUnits()
                        : Math.max(0, profile.defaultComputeUnits());

        int sharedMem = vkDevice.maxComputeSharedMemorySize();

        int microMaxPixels;
        int microCutoutMaxPixels;
        int heavyTileChunkQuads = profile.heavyTileChunkQuads();
        if (viewportWidth > 0 && viewportHeight > 0) {
            microMaxPixels =
                    profile.solveMicroMaxPixels(viewportWidth, viewportHeight, computeUnits, tier);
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

        int translucentBatchSize = sharedMem >= SHARED_MEM_48K ? 8 : 4;
        boolean shaderSharedInt64Atomics = vkDevice.shaderSharedInt64Atomics();

        long vram = vkDevice.dedicatedVramBytes();
        VmaBufferFactory.ArenaCapacityConfig arenaCap = solveArenaCapacityConfig(vkDevice);
        int quadArenaCapacity = arenaCap.voxelQuadCapacity();
        int maxResidentSections =
                Math.min(arenaCap.maxSectionSlots(), PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS);
        int maxSetupQuads;
        int maxFrustumDist;
        int retentionDist;
        if (tier == GpuArchitectureTier.TBDR || (vram > 0L && vram < VRAM_4_GIB)) {
            maxSetupQuads = 524_288;
            maxFrustumDist = 16;
            retentionDist = 16;
        } else if (vram >= VRAM_7_GIB) {
            maxSetupQuads = 2_097_152;
            maxFrustumDist = 128;
            retentionDist = 128;
        } else {
            maxSetupQuads = 1_048_576;
            maxFrustumDist = 64;
            retentionDist = 64;
        }

        maxSetupQuads = Math.min(maxSetupQuads, FrameUniformsLayout.MAX_RASTER_QUADS);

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
                shaderSharedInt64Atomics,
                quadArenaCapacity,
                maxSetupQuads,
                maxResidentSections,
                maxFrustumDist,
                retentionDist,
                computeUnits);
    }

    /**
     * Solves decoupled Arena V3 capacities per Carbon §2.1 4-tier VRAM allocation table, enforcing
     * the hard {@code <= 2.45 GiB (2,508.8 MiB)} Arena V3 + 24 MiB {@code ClipmapVolume3D} ceiling
     * on 8 GB GPUs.
     */
    public static VmaBufferFactory.ArenaCapacityConfig solveArenaCapacityConfig(
            VulkanPhysicalDeviceInfo vkDevice) {
        Objects.requireNonNull(vkDevice, "vkDevice");
        GpuArchitectureTier tier =
                GpuArchitectureTier.classify(
                        vkDevice.vendorId(), vkDevice.deviceType(), vkDevice.deviceName());
        long vram = vkDevice.dedicatedVramBytes();
        VmaBufferFactory.ArenaCapacityConfig cfg;
        if (tier == GpuArchitectureTier.TBDR || (vram > 0L && vram < VRAM_4_GIB)) {
            cfg =
                    new VmaBufferFactory.ArenaCapacityConfig(
                            2_097_152, 524_288, 16_384, 4_096, 8_192);
        } else if (vram >= 12L * 1024L * 1024L * 1024L) {
            cfg =
                    new VmaBufferFactory.ArenaCapacityConfig(
                            67_108_864,
                            16_777_216,
                            PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS,
                            32_768,
                            262_144);
        } else if (vram >= VRAM_7_GIB) {
            // 8 GB baseline (e.g. GTX 1070): VOXEL_QUADS 384 MiB (50,331,648 slots) +
            // STATIC_GENERAL_QUAD 640 MiB (8,388,608) + SECTION_META 16 MiB (262,144) +
            // LIGHT_GRID 182.25 MiB (32,768) + BIOME_PALETTE 128 MiB (131,072) = 1,362.4 MiB Arena
            // V3.
            cfg =
                    new VmaBufferFactory.ArenaCapacityConfig(
                            50_331_648,
                            8_388_608,
                            PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS,
                            32_768,
                            131_072);
        } else {
            cfg =
                    new VmaBufferFactory.ArenaCapacityConfig(
                            8_388_608, 2_097_152, 65_536, 8_192, 32_768);
        }
        if (vram > 0L && vram <= 9L * 1024L * 1024L * 1024L) {
            long total =
                    VmaBufferFactory.totalPoolBytes(
                                    VmaBufferFactory.createDecoupledArenaPoolSpecs(cfg))
                            + VmaBufferFactory.CLIPMAP_VOLUME_3D_BYTES;
            if (total > VmaBufferFactory.VRAM_8GB_ARENA_AND_VOLUME_CAP_BYTES) {
                throw new IllegalStateException(
                        "8 GB Arena V3 budget exceeded 2.45 GiB cap: " + total);
            }
        }
        return cfg;
    }

    public static int[] solveActiveMicroThresholds(
            HardwareSnapshot hw, int viewportWidth, int viewportHeight) {
        if (hw == null || hw == HardwareSnapshot.UNKNOWN) {
            return new int[] {16, 8};
        }
        return solveMicroThresholds(
                hw.architectureTier(),
                hw.vendorId(),
                hw.gpuName(),
                hw.computeUnits(),
                viewportWidth,
                viewportHeight);
    }

    public static int solveActiveHeavyTileChunkQuads(
            HardwareSnapshot hw, int viewportWidth, int viewportHeight) {
        int baseChunk = hw != null && hw.heavyTileChunkQuads() > 0 ? hw.heavyTileChunkQuads() : 256;
        int cus = hw != null && hw.computeUnits() > 0 ? hw.computeUnits() : 16;
        return solveDynamicHeavyTileChunkQuads(baseChunk, viewportWidth, viewportHeight, cus);
    }

    private record CachedViewportSnapshot(
            HardwareSnapshot baseHw,
            int viewportWidth,
            int viewportHeight,
            HardwareSnapshot resolved) {}

    private static volatile CachedViewportSnapshot lastViewportSnapshot;

    public static HardwareSnapshot resolveSnapshotForViewport(
            HardwareSnapshot baseHw, int viewportWidth, int viewportHeight) {
        if (baseHw == null
                || baseHw == HardwareSnapshot.UNKNOWN
                || viewportWidth <= 0
                || viewportHeight <= 0) {
            return baseHw != null ? baseHw : HardwareSnapshot.UNKNOWN;
        }
        CachedViewportSnapshot cached = lastViewportSnapshot;
        if (cached != null
                && cached.baseHw == baseHw
                && cached.viewportWidth == viewportWidth
                && cached.viewportHeight == viewportHeight) {
            return cached.resolved;
        }
        int[] micro = solveActiveMicroThresholds(baseHw, viewportWidth, viewportHeight);
        int activeChunk = solveActiveHeavyTileChunkQuads(baseHw, viewportWidth, viewportHeight);
        HardwareSnapshot resolved;
        if (baseHw.microMaxPixels() == micro[0]
                && baseHw.microCutoutMaxPixels() == micro[1]
                && baseHw.heavyTileChunkQuads() == activeChunk) {
            resolved = baseHw;
        } else {
            resolved =
                    new HardwareSnapshot(
                            baseHw.gpuName(),
                            baseHw.vendorId(),
                            baseHw.architectureTier(),
                            baseHw.vulkanApiVersion(),
                            baseHw.computeUnits(),
                            baseHw.subgroupSize(),
                            baseHw.maxSharedMemoryBytes(),
                            baseHw.dedicatedVramBytes(),
                            baseHw.shaderBufferInt64Atomics(),
                            baseHw.shaderSharedInt64Atomics(),
                            baseHw.bindlessTextures(),
                            baseHw.subgroupSizeControl(),
                            baseHw.samplerFilterMinmax(),
                            baseHw.hasPackedDp4a(),
                            micro[0],
                            micro[1],
                            activeChunk,
                            baseHw.rasterBatchSize(),
                            baseHw.translucentBatchSize());
        }
        lastViewportSnapshot =
                new CachedViewportSnapshot(baseHw, viewportWidth, viewportHeight, resolved);
        return resolved;
    }
}
