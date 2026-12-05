package dev.voxelc.api;

import java.util.Locale;
import java.util.Objects;

/**
 * Pure JDK 25 theoretical GPU occupancy and limiter model across NVIDIA (Pascal–Ada) and AMD
 * (GCN 5 / RDNA 2 / RDNA 3) compute architectures.
 */
public final class GpuOccupancyModel {

    /**
     * Representative GPU compute architectures supported by static and live ISA occupancy analysis.
     */
    public enum ArchProfile {
        PASCAL_SM61("sm_61", "NVIDIA Pascal (sm_61)", "NVIDIA", 32, 64, 32,
                65_536, 4, 256, 0, 0, 1, 98_304, 256, false, 0, 0, 0, 0),
        TURING_SM75("sm_75", "NVIDIA Turing (sm_75)", "NVIDIA", 32, 32, 16,
                65_536, 4, 256, 0, 0, 1, 65_536, 256, false, 0, 0, 0, 0),
        AMPERE_SM86("sm_86", "NVIDIA Ampere (sm_86)", "NVIDIA", 32, 48, 16,
                65_536, 4, 256, 0, 0, 1, 102_400, 128, false, 0, 0, 0, 0),
        ADA_SM89("sm_89", "NVIDIA Ada (sm_89)", "NVIDIA", 32, 48, 24,
                65_536, 4, 256, 0, 0, 1, 102_400, 128, false, 0, 0, 0, 0),
        RDNA2_GFX1030("gfx1030", "AMD RDNA 2 (gfx1030)", "AMD", 32, 32, 16,
                0, 0, 0, 1_024, 8, 2, 65_536, 256, true, 0, 0, 96, 106),
        RDNA3_GFX1100("gfx1100", "AMD RDNA 3 (gfx1100)", "AMD", 32, 32, 16,
                0, 0, 0, 1_536, 24, 2, 65_536, 512, true, 0, 0, 96, 106),
        GCN5_VEGA("gfx900", "AMD GCN 5 / Vega (gfx900)", "AMD", 64, 40, 16,
                0, 0, 0, 256, 4, 4, 65_536, 256, true, 800, 16, 80, 102);

        private final String id;
        private final String displayName;
        private final String vendor;
        private final int waveSize;
        private final int maxWarpsPerCu;
        private final int maxBlocksPerCu;
        private final int regFilePerCu;
        private final int subPartitions;
        private final int regAllocUnit;
        private final int vgprsPerSimd;
        private final int vgprAllocUnit;
        private final int simdsPerCu;
        private final int maxSharedBytesPerCu;
        private final int sharedAllocUnit;
        private final boolean hasSgpr;
        private final int sgprsPerSimd;
        private final int sgprAllocUnit;
        private final int sgprSoftTarget;
        private final int sgprArchCap;

        ArchProfile(
                String id,
                String displayName,
                String vendor,
                int waveSize,
                int maxWarpsPerCu,
                int maxBlocksPerCu,
                int regFilePerCu,
                int subPartitions,
                int regAllocUnit,
                int vgprsPerSimd,
                int vgprAllocUnit,
                int simdsPerCu,
                int maxSharedBytesPerCu,
                int sharedAllocUnit,
                boolean hasSgpr,
                int sgprsPerSimd,
                int sgprAllocUnit,
                int sgprSoftTarget,
                int sgprArchCap
        ) {
            this.id = id;
            this.displayName = displayName;
            this.vendor = vendor;
            this.waveSize = waveSize;
            this.maxWarpsPerCu = maxWarpsPerCu;
            this.maxBlocksPerCu = maxBlocksPerCu;
            this.regFilePerCu = regFilePerCu;
            this.subPartitions = subPartitions;
            this.regAllocUnit = regAllocUnit;
            this.vgprsPerSimd = vgprsPerSimd;
            this.vgprAllocUnit = vgprAllocUnit;
            this.simdsPerCu = simdsPerCu;
            this.maxSharedBytesPerCu = maxSharedBytesPerCu;
            this.sharedAllocUnit = sharedAllocUnit;
            this.hasSgpr = hasSgpr;
            this.sgprsPerSimd = sgprsPerSimd;
            this.sgprAllocUnit = sgprAllocUnit;
            this.sgprSoftTarget = sgprSoftTarget;
            this.sgprArchCap = sgprArchCap;
        }

        public String id() {
            return id;
        }

        public String displayName() {
            return displayName;
        }

        public String vendor() {
            return vendor;
        }

        public int waveSize() {
            return waveSize;
        }

        public int maxWarpsPerCu() {
            return maxWarpsPerCu;
        }

        public int maxBlocksPerCu() {
            return maxBlocksPerCu;
        }

        public int regFilePerCu() {
            return regFilePerCu;
        }

        public int subPartitions() {
            return subPartitions;
        }

        public int regAllocUnit() {
            return regAllocUnit;
        }

        public int vgprsPerSimd() {
            return vgprsPerSimd;
        }

        public int vgprAllocUnit() {
            return vgprAllocUnit;
        }

        public int simdsPerCu() {
            return simdsPerCu;
        }

        public int maxSharedBytesPerCu() {
            return maxSharedBytesPerCu;
        }

        public int sharedAllocUnit() {
            return sharedAllocUnit;
        }

        public boolean hasSgpr() {
            return hasSgpr;
        }

        public int sgprsPerSimd() {
            return sgprsPerSimd;
        }

        public int sgprAllocUnit() {
            return sgprAllocUnit;
        }

        public int sgprSoftTarget() {
            return sgprSoftTarget;
        }

        public int sgprArchCap() {
            return sgprArchCap;
        }
    }

    /**
     * Computed occupancy breakdown for one kernel configuration on one {@link ArchProfile}.
     */
    public record OccupancyResult(
            ArchProfile profile,
            int activeBlocksPerCu,
            int activeWarpsPerCu,
            int maxWarpsPerCu,
            double occupancyPct,
            String limiter,
            int blocksByRegs,
            int blocksBySgpr,
            int blocksByLds,
            int blocksByMaxBlocks,
            int blocksByWarps
    ) {
        public OccupancyResult {
            Objects.requireNonNull(profile, "profile");
            limiter = Objects.requireNonNullElse(limiter, "Unknown");
        }

        /**
         * Formats a concise summary string (e.g. {@code "50.0% (4b, LDS)"}) or {@code "-"} if invalid.
         */
        public String formatCompact() {
            if (maxWarpsPerCu <= 0 || activeBlocksPerCu < 0 || "Invalid".equals(limiter)) {
                return "-";
            }
            return String.format(Locale.ROOT, "%.1f%% (%db, %s)", occupancyPct, activeBlocksPerCu, limiter);
        }
    }

    private GpuOccupancyModel() {
    }

    /**
     * Calculates theoretical compute occupancy and binding limiter on {@code profile}.
     *
     * @param profile        target architecture profile
     * @param wgThreads      workgroup thread count ({@code > 0})
     * @param vgprs          vector/general registers per thread ({@code >= 0})
     * @param sgprs          scalar registers per wavefront ({@code >= 0}; used on AMD)
     * @param sharedMemBytes static/driver workgroup shared memory in bytes ({@code >= 0})
     * @return immutable {@link OccupancyResult}
     */
    public static OccupancyResult calculate(
            ArchProfile profile,
            int wgThreads,
            int vgprs,
            int sgprs,
            long sharedMemBytes
    ) {
        Objects.requireNonNull(profile, "profile");
        if (wgThreads <= 0 || vgprs < 0 || sgprs < 0 || sharedMemBytes < 0L) {
            return new OccupancyResult(profile, 0, 0, profile.maxWarpsPerCu(), 0.0, "Invalid", 0, 0, 0, 0, 0);
        }

        int warpsPerBlock = ceilDiv(wgThreads, profile.waveSize());
        if (warpsPerBlock > profile.maxWarpsPerCu()) {
            return new OccupancyResult(profile, 0, 0, profile.maxWarpsPerCu(), 0.0, "OverLimit", 0, 0, 0, 0, 0);
        }

        int blocksByWarps = profile.maxWarpsPerCu() / warpsPerBlock;
        int blocksByMaxBlocks = profile.maxBlocksPerCu();
        int blocksByRegs = computeBlocksByRegs(profile, warpsPerBlock, blocksByWarps, vgprs);
        int blocksBySgpr = computeBlocksBySgpr(profile, warpsPerBlock, blocksByWarps, sgprs);

        long ldsPerBlock = sharedMemBytes > 0L ? ceilToLong(sharedMemBytes, profile.sharedAllocUnit()) : 0L;
        int blocksByLds = ldsPerBlock > 0L
                ? (int) Math.min(blocksByWarps, profile.maxSharedBytesPerCu() / ldsPerBlock)
                : blocksByWarps;

        int activeBlocks = Math.min(blocksByWarps,
                Math.min(blocksByMaxBlocks,
                        Math.min(blocksByRegs, Math.min(blocksBySgpr, blocksByLds))));
        activeBlocks = Math.max(0, activeBlocks);

        int activeWarps = Math.min(profile.maxWarpsPerCu(), activeBlocks * warpsPerBlock);
        double pct = (activeWarps * 100.0) / profile.maxWarpsPerCu();

        String limiter;
        if (activeBlocks <= 0) {
            limiter = "OverLimit";
        } else if (activeBlocks < blocksByWarps) {
            if (blocksByLds == activeBlocks) {
                limiter = "LDS";
            } else if (blocksByRegs == activeBlocks) {
                limiter = "Regs";
            } else if (blocksBySgpr == activeBlocks) {
                limiter = "SGPR";
            } else {
                limiter = "MaxBlocks";
            }
        } else {
            limiter = "MaxWarps";
        }

        return new OccupancyResult(
                profile,
                activeBlocks,
                activeWarps,
                profile.maxWarpsPerCu(),
                pct,
                limiter,
                blocksByRegs,
                blocksBySgpr,
                blocksByLds,
                blocksByMaxBlocks,
                blocksByWarps);
    }

    /**
     * Resolves an {@link ArchProfile} by architecture id (e.g. {@code "sm_61"}, {@code "gfx1100"}) or enum name,
     * defaulting to {@link ArchProfile#PASCAL_SM61}.
     */
    public static ArchProfile fromId(String id) {
        if (id == null || id.isBlank()) {
            return ArchProfile.PASCAL_SM61;
        }
        String norm = id.trim().toLowerCase(Locale.ROOT);
        for (ArchProfile p : ArchProfile.values()) {
            if (p.id.equals(norm) || p.name().toLowerCase(Locale.ROOT).equals(norm)) {
                return p;
            }
        }
        return ArchProfile.PASCAL_SM61;
    }

    /**
     * Infers the best matching {@link ArchProfile} from reported GPU name, PCI vendor ID, subgroup size,
     * and maximum shared memory limit.
     */
    public static ArchProfile inferProfile(String gpuName, int vendorId, int subgroupSize, int maxSharedMemoryBytes) {
        String lower = gpuName == null ? "" : gpuName.toLowerCase(Locale.ROOT);
        if (vendorId == 0x10DE || lower.contains("nvidia") || lower.contains("geforce")
                || lower.contains("quadro") || lower.contains("rtx") || lower.contains("gtx")) {
            if (lower.contains("rtx 40") || lower.contains("rtx 50") || lower.contains("ada") || lower.contains("l40")) {
                return ArchProfile.ADA_SM89;
            }
            if (lower.contains("rtx 30") || lower.contains("a100") || lower.contains("a40") || lower.contains("ampere")) {
                return ArchProfile.AMPERE_SM86;
            }
            if (lower.contains("rtx 20") || lower.contains("gtx 16") || lower.contains("turing")) {
                return ArchProfile.TURING_SM75;
            }
            if (lower.contains("gtx 10") || lower.contains("titan x") || lower.contains("pascal") || lower.contains("p100")) {
                return ArchProfile.PASCAL_SM61;
            }
            return maxSharedMemoryBytes >= 100_000 ? ArchProfile.AMPERE_SM86 : ArchProfile.PASCAL_SM61;
        }
        if (vendorId == 0x1002 || lower.contains("amd") || lower.contains("radeon") || lower.contains("radv")) {
            if (lower.contains("rx 7") || lower.contains("7900") || lower.contains("7800")
                    || lower.contains("7700") || lower.contains("7600")
                    || lower.contains("rdna 3") || lower.contains("gfx11")) {
                return ArchProfile.RDNA3_GFX1100;
            }
            if (lower.contains("rx 6") || lower.contains("6900") || lower.contains("6800")
                    || lower.contains("6700") || lower.contains("6600")
                    || lower.contains("rdna 2") || lower.contains("gfx10")) {
                return ArchProfile.RDNA2_GFX1030;
            }
            if (lower.contains("vega") || lower.contains("gfx9") || subgroupSize == 64) {
                return ArchProfile.GCN5_VEGA;
            }
            return ArchProfile.RDNA3_GFX1100;
        }
        return subgroupSize == 64 ? ArchProfile.GCN5_VEGA : ArchProfile.PASCAL_SM61;
    }

    private static int computeBlocksByRegs(ArchProfile profile, int warpsPerBlock, int blocksByWarps, int vgprs) {
        if (vgprs <= 0) {
            return blocksByWarps;
        }
        if (!profile.hasSgpr()) {
            int regsPerWarp = ceilToInt(vgprs * profile.waveSize(), profile.regAllocUnit());
            if (regsPerWarp <= 0) {
                return blocksByWarps;
            }
            int warpsPerSubPart = (profile.regFilePerCu() / profile.subPartitions()) / regsPerWarp;
            int maxWarpsByRegs = Math.min(profile.maxWarpsPerCu(), warpsPerSubPart * profile.subPartitions());
            return maxWarpsByRegs / warpsPerBlock;
        }
        int allocVgprs = ceilToInt(vgprs, profile.vgprAllocUnit());
        if (allocVgprs <= 0) {
            return blocksByWarps;
        }
        int maxWavesPerSimd = Math.min(
                profile.maxWarpsPerCu() / profile.simdsPerCu(),
                profile.vgprsPerSimd() / allocVgprs);
        return (maxWavesPerSimd * profile.simdsPerCu()) / warpsPerBlock;
    }

    private static int computeBlocksBySgpr(ArchProfile profile, int warpsPerBlock, int blocksByWarps, int sgprs) {
        if (!profile.hasSgpr() || sgprs <= 0) {
            return blocksByWarps;
        }
        if (profile.sgprArchCap() > 0 && sgprs > profile.sgprArchCap()) {
            return 0;
        }
        if (profile.sgprsPerSimd() <= 0) {
            return blocksByWarps;
        }
        int allocSgprs = ceilToInt(sgprs, profile.sgprAllocUnit());
        int maxWavesPerSimd = Math.min(
                profile.maxWarpsPerCu() / profile.simdsPerCu(),
                profile.sgprsPerSimd() / allocSgprs);
        return (maxWavesPerSimd * profile.simdsPerCu()) / warpsPerBlock;
    }

    private static int ceilDiv(int a, int b) {
        return (a + b - 1) / b;
    }

    private static int ceilToInt(int value, int step) {
        if (value <= 0 || step <= 1) {
            return value;
        }
        return ((value + step - 1) / step) * step;
    }

    private static long ceilToLong(long value, long step) {
        if (value <= 0L || step <= 1L) {
            return value;
        }
        return ((value + step - 1L) / step) * step;
    }
}
