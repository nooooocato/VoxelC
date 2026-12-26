package dev.voxelc.api;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Vendor-agnostic decoded driver ISA statistics extracted from {@link PipelineExecutableReport},
 * supporting NVIDIA ({@code Register Count}, low-32-bit {@code Local Memory Size}), AMD ({@code
 * VGPRs}, {@code SGPRs}, {@code Scratch}), and Intel ({@code GRF}, {@code SIMD/Dispatch width},
 * {@code Spill/Fill count}).
 *
 * @param passName canonical compute pass name
 * @param subgroupSize driver-reported subgroup/wave/SIMD width ({@code 0} if unknown)
 * @param workgroupThreads workgroup thread count (falls back to pass defaults if omitted)
 * @param vgprs vector registers or GRFs allocated per thread/lane
 * @param sgprs scalar registers allocated per wavefront (AMD; {@code 0} otherwise)
 * @param sharedMemoryBytes workgroup shared memory / LDS / SLM usage in bytes
 * @param explicitSpillBytes explicit driver-reported spill or scratch bytes
 * @param spillInstructionCount explicit driver-reported spill/fill instruction count
 * @param localMemoryBytes decoded low-32-bit local memory size in bytes
 * @param localMemoryFlaggedHigh32 whether NVIDIA driver set high-32-bit metadata flags on local
 *     memory
 * @param stackSizeBytes driver-reported per-thread stack size in bytes
 * @param binarySizeBytes compiled executable ISA binary/code size in bytes
 */
public record DriverIsaMetrics(
        String passName,
        int subgroupSize,
        int workgroupThreads,
        int vgprs,
        int sgprs,
        long sharedMemoryBytes,
        long explicitSpillBytes,
        long spillInstructionCount,
        long localMemoryBytes,
        boolean localMemoryFlaggedHigh32,
        long stackSizeBytes,
        long binarySizeBytes) {

    /**
     * Legacy set of passes previously allowed bounded dynamic-local-array scratch memory. Empty as
     * of Stage 1 Phase 1 Task 3: 100% of compute passes enforce strict {@code 0 B} local/scratch
     * memory across all architectures.
     */
    public static final Set<String> KNOWN_DYNAMIC_LOCAL_ARRAY_PASSES = Set.of();

    /** Cross-vendor scratch headroom (bytes): strictly {@code 0 B} repo-wide. */
    public static final long CROSS_VENDOR_DYNAMIC_ARRAY_SCRATCH_CAP = 0L;

    /**
     * Calibrated NVIDIA Pascal ({@code sm_61}) low-32-bit {@code Local Memory Size} baselines
     * (empty: strict {@code 0 B} across 100% of passes).
     */
    private static final Map<String, Long> PASCAL_SM61_LOCAL_MEMORY_BYTES = Map.of();

    public DriverIsaMetrics {
        passName = Objects.requireNonNullElse(passName, "");
    }

    /**
     * Decodes a {@link PipelineExecutableReport} across NVIDIA, AMD RADV/AMDVLK, Intel ANV/Windows,
     * and Mesa drivers.
     *
     * @param report pipeline executable report from {@code VK_KHR_pipeline_executable_properties}
     * @return decoded {@link DriverIsaMetrics}
     */
    public static DriverIsaMetrics fromReport(PipelineExecutableReport report) {
        Objects.requireNonNull(report, "report");
        String passName = report.passName();
        int wgThreads = 0;
        int subgroupWidth = report.subgroupSize();
        int vgprs = 0;
        int sgprs = 0;
        long sharedMem = 0L;
        long explicitSpillBytes = 0L;
        long spillInstrCount = 0L;
        long localMem = 0L;
        boolean localFlaggedHigh32 = false;
        long stackSize = 0L;
        long binarySize = 0L;

        for (ExecutableStatistic stat : report.statistics()) {
            String lower = stat.name().toLowerCase(Locale.ROOT);
            long rawVal = decodeUnsignedLong(stat.value());
            if (lower.contains("workgroup thread")) {
                wgThreads = (int) Math.min(Integer.MAX_VALUE, rawVal);
            } else if ((lower.contains("dispatch width") || lower.contains("simd width"))
                    && subgroupWidth <= 0) {
                subgroupWidth = (int) Math.min(Integer.MAX_VALUE, rawVal);
            } else if (lower.contains("sgpr")) {
                sgprs = (int) Math.min(Integer.MAX_VALUE, rawVal);
            } else if (lower.contains("vgpr")
                    || lower.contains("register count")
                    || lower.contains("grf")) {
                vgprs = (int) Math.min(Integer.MAX_VALUE, rawVal);
            } else if (lower.contains("shared memory")
                    || lower.contains("lds")
                    || lower.contains("slm")) {
                sharedMem = Math.max(sharedMem, rawVal);
            } else if ((lower.contains("spill") || lower.contains("fill"))
                    && lower.contains("count")) {
                spillInstrCount += Math.max(0L, rawVal);
            } else if (lower.contains("spill") || lower.contains("scratch")) {
                explicitSpillBytes += Math.max(0L, rawVal);
            } else if (lower.contains("local memory")) {
                localMem += (rawVal & 0xFFFFFFFFL);
                if ((rawVal >>> 32) != 0L) {
                    localFlaggedHigh32 = true;
                }
            } else if (lower.contains("stack size")) {
                stackSize = rawVal;
            } else if (lower.contains("binary size") || lower.contains("code size")) {
                binarySize = rawVal;
            }
        }

        if (wgThreads <= 0) {
            wgThreads = defaultWorkgroupThreads(passName);
        }

        return new DriverIsaMetrics(
                passName,
                subgroupWidth,
                wgThreads,
                vgprs,
                sgprs,
                sharedMem,
                explicitSpillBytes,
                spillInstrCount,
                localMem,
                localFlaggedHigh32,
                stackSize,
                binarySize);
    }

    /**
     * Returns the calibrated Pascal {@code sm_61} local-memory baseline in bytes for {@code
     * passName}.
     */
    public static long maxAllowedLocalMemoryBytes(String passName) {
        return maxAllowedLocalScratchBytes(passName, GpuOccupancyModel.ArchProfile.PASCAL_SM61);
    }

    /**
     * Returns the vendor-portable local/scratch byte limit for {@code passName} on {@code profile}:
     * strictly {@code 0 B} across 100% of compute passes and architectures as of Stage 1.
     */
    public static long maxAllowedLocalScratchBytes(
            String passName, GpuOccupancyModel.ArchProfile profile) {
        if (passName == null) {
            return 0L;
        }
        String upper = passName.toUpperCase(Locale.ROOT);
        if (!KNOWN_DYNAMIC_LOCAL_ARRAY_PASSES.contains(upper)) {
            return 0L;
        }
        if (profile == GpuOccupancyModel.ArchProfile.PASCAL_SM61) {
            return PASCAL_SM61_LOCAL_MEMORY_BYTES.getOrDefault(
                    upper, CROSS_VENDOR_DYNAMIC_ARRAY_SCRATCH_CAP);
        }
        return CROSS_VENDOR_DYNAMIC_ARRAY_SCRATCH_CAP;
    }

    /**
     * Returns the default compute workgroup thread count for known VoxelC passes when the report
     * does not embed {@code "Workgroup Threads"}.
     */
    public static int defaultWorkgroupThreads(String passName) {
        if (passName == null) {
            return 64;
        }
        return switch (passName.toUpperCase(Locale.ROOT)) {
            case "TILE_PREFIX_SUM", "HIZ_BUILD", "HIZ_BUILD_PASS_A", "HIZ_BUILD_PASS_B" -> 256;
            case "RASTER_LARRABEE", "RASTER_LARRABEE_CUTOUT", "RASTER_TRANSLUCENT" -> 128;
            default -> 64;
        };
    }

    /**
     * Returns {@code true} when any spill instruction count or excess spill/scratch bytes are
     * detected.
     */
    public boolean hasSpillOrScratchViolation(GpuOccupancyModel.ArchProfile profile) {
        if (spillInstructionCount > 0L) {
            return true;
        }
        if (profile == GpuOccupancyModel.ArchProfile.PASCAL_SM61 && explicitSpillBytes > 0L) {
            return true;
        }
        return (explicitSpillBytes + localMemoryBytes)
                > maxAllowedLocalScratchBytes(passName, profile);
    }

    /** Returns {@code true} when explicit driver spill/scratch bytes exceed {@code 0}. */
    public boolean hasExplicitSpillViolation() {
        return explicitSpillBytes > 0L || spillInstructionCount > 0L;
    }

    /**
     * Returns {@code true} when decoded local/scratch memory exceeds {@code profile}'s baseline.
     */
    public boolean hasLocalMemoryRegression(GpuOccupancyModel.ArchProfile profile) {
        return localMemoryBytes > maxAllowedLocalScratchBytes(passName, profile);
    }

    /** Returns {@code true} when decoded local memory exceeds Pascal {@code sm_61}'s baseline. */
    public boolean hasLocalMemoryRegression() {
        return hasLocalMemoryRegression(GpuOccupancyModel.ArchProfile.PASCAL_SM61);
    }

    /** Returns {@code true} when any decoded local or scratch memory bytes are present. */
    public boolean hasAnyLocalMemory() {
        return localMemoryBytes > 0L || explicitSpillBytes > 0L;
    }

    /** Returns {@code true} when SGPR count exceeds {@code profile}'s soft target. */
    public boolean hasSgprSoftWarning(GpuOccupancyModel.ArchProfile profile) {
        return profile != null
                && sgprs > 0
                && profile.sgprSoftTarget() > 0
                && sgprs > profile.sgprSoftTarget();
    }

    /** Returns {@code true} when SGPR count exceeds {@code profile}'s hardware cap. */
    public boolean hasSgprHardViolation(GpuOccupancyModel.ArchProfile profile) {
        return profile != null
                && sgprs > 0
                && profile.sgprArchCap() > 0
                && sgprs > profile.sgprArchCap();
    }

    /** Computes theoretical occupancy for these decoded driver stats on {@code profile}. */
    public GpuOccupancyModel.OccupancyResult computeOccupancy(
            GpuOccupancyModel.ArchProfile profile) {
        return GpuOccupancyModel.calculate(
                profile, workgroupThreads, subgroupSize, vgprs, sgprs, sharedMemoryBytes);
    }

    /**
     * Decodes an unsigned long or numeric string into {@code long}, returning {@code 0L} when
     * unparseable.
     */
    public static long decodeUnsignedLong(String raw) {
        if (raw == null) {
            return 0L;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return 0L;
        }
        try {
            if (trimmed.startsWith("0x") || trimmed.startsWith("0X")) {
                return Long.parseUnsignedLong(trimmed.substring(2), 16);
            }
            return Long.parseUnsignedLong(trimmed);
        } catch (NumberFormatException _) {
            try {
                double d = Double.parseDouble(trimmed);
                return Double.isFinite(d) && d > 0.0 ? (long) d : 0L;
            } catch (NumberFormatException _) {
                return 0L;
            }
        }
    }
}
