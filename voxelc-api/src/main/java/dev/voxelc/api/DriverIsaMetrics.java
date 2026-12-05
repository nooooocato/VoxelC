package dev.voxelc.api;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Vendor-agnostic decoded driver ISA statistics extracted from {@link PipelineExecutableReport},
 * including NVIDIA {@code Local Memory Size} low-32-bit decoding and cross-vendor SGPR/spill checks.
 */
public record DriverIsaMetrics(
        String passName,
        int subgroupSize,
        int workgroupThreads,
        int vgprs,
        int sgprs,
        long sharedMemoryBytes,
        long explicitSpillBytes,
        long localMemoryBytes,
        boolean localMemoryFlaggedHigh32,
        long stackSizeBytes,
        long binarySizeBytes
) {

    /**
     * Known NVIDIA Vulkan driver local-memory baselines for passes using small dynamically indexed
     * local scratch arrays (low 32 bits of {@code Local Memory Size}; {@code ptxas} still reports
     * {@code 0/0} register spills).
     */
    private static final Map<String, Long> ALLOWED_NVIDIA_LOCAL_MEMORY_BYTES = Map.of(
            "BLIT_VOXEL", 16L,
            "QUAD_SETUP", 96L,
            "QUAD_SETUP_DYNAMIC", 144L,
            "QUAD_SETUP_GENERAL", 160L
    );

    public DriverIsaMetrics {
        passName = Objects.requireNonNullElse(passName, "");
    }

    /**
     * Decodes a {@link PipelineExecutableReport} across NVIDIA, AMD RADV/AMDVLK, and Mesa/Intel drivers.
     *
     * @param report pipeline executable report from {@code VK_KHR_pipeline_executable_properties}
     * @return decoded {@link DriverIsaMetrics}
     */
    public static DriverIsaMetrics fromReport(PipelineExecutableReport report) {
        Objects.requireNonNull(report, "report");
        String passName = report.passName();
        int wgThreads = 0;
        int vgprs = 0;
        int sgprs = 0;
        long sharedMem = 0L;
        long explicitSpill = 0L;
        long localMem = 0L;
        boolean localFlaggedHigh32 = false;
        long stackSize = 0L;
        long binarySize = 0L;

        for (ExecutableStatistic stat : report.statistics()) {
            String lower = stat.name().toLowerCase(Locale.ROOT);
            long rawVal = decodeUnsignedLong(stat.value());
            if (lower.contains("workgroup thread")) {
                wgThreads = (int) Math.min(Integer.MAX_VALUE, rawVal);
            } else if (lower.contains("sgpr")) {
                sgprs = (int) Math.min(Integer.MAX_VALUE, rawVal);
            } else if (lower.contains("vgpr") || lower.contains("register count")) {
                vgprs = (int) Math.min(Integer.MAX_VALUE, rawVal);
            } else if (lower.contains("shared memory") || lower.contains("lds") || lower.contains("slm")) {
                sharedMem = Math.max(sharedMem, rawVal);
            } else if (lower.contains("spill") || lower.contains("scratch")) {
                explicitSpill += Math.max(0L, rawVal);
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
                report.subgroupSize(),
                wgThreads,
                vgprs,
                sgprs,
                sharedMem,
                explicitSpill,
                localMem,
                localFlaggedHigh32,
                stackSize,
                binarySize);
    }

    /**
     * Returns the calibrated low-32-bit NVIDIA {@code Local Memory Size} baseline in bytes for {@code passName}.
     */
    public static long maxAllowedLocalMemoryBytes(String passName) {
        if (passName == null) {
            return 0L;
        }
        return ALLOWED_NVIDIA_LOCAL_MEMORY_BYTES.getOrDefault(passName.toUpperCase(Locale.ROOT), 0L);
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
            case "TILE_PREFIX_SUM", "HIZ_BUILD" -> 256;
            case "RASTER_LARRABEE", "RASTER_LARRABEE_CUTOUT", "RASTER_TRANSLUCENT" -> 128;
            default -> 64;
        };
    }

    /** Returns {@code true} when explicit driver spill/scratch bytes exceed {@code 0}. */
    public boolean hasExplicitSpillViolation() {
        return explicitSpillBytes > 0L;
    }

    /** Returns {@code true} when decoded local memory exceeds the calibrated per-pass baseline. */
    public boolean hasLocalMemoryRegression() {
        return localMemoryBytes > maxAllowedLocalMemoryBytes(passName);
    }

    /** Returns {@code true} when any decoded local memory bytes are present. */
    public boolean hasAnyLocalMemory() {
        return localMemoryBytes > 0L;
    }

    /** Returns {@code true} when SGPR count exceeds {@code profile}'s soft target. */
    public boolean hasSgprSoftWarning(GpuOccupancyModel.ArchProfile profile) {
        return profile != null && sgprs > 0 && profile.sgprSoftTarget() > 0 && sgprs > profile.sgprSoftTarget();
    }

    /** Returns {@code true} when SGPR count exceeds {@code profile}'s hardware cap. */
    public boolean hasSgprHardViolation(GpuOccupancyModel.ArchProfile profile) {
        return profile != null && sgprs > 0 && profile.sgprArchCap() > 0 && sgprs > profile.sgprArchCap();
    }

    /** Computes theoretical occupancy for these decoded driver stats on {@code profile}. */
    public GpuOccupancyModel.OccupancyResult computeOccupancy(GpuOccupancyModel.ArchProfile profile) {
        return GpuOccupancyModel.calculate(profile, workgroupThreads, vgprs, sgprs, sharedMemoryBytes);
    }

    /** Decodes an unsigned long or numeric string into {@code long}, returning {@code 0L} when unparseable. */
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
