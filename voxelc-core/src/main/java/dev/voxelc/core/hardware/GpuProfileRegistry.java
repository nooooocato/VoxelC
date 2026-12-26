package dev.voxelc.core.hardware;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Composable classpath JSON GPU Profile loader implementing the 5-level cascade ({@code
 * [DEC-20261207-06]}): {@code default -> tier (imr/tbdr) -> vendor -> arch -> chip}.
 */
public final class GpuProfileRegistry {

    private static final String RESOURCE_PREFIX = "/gpu_profiles/";
    private static final Pattern ENTRY_PATTERN =
            Pattern.compile("\"([a-zA-Z0-9_]+)\"\\s*:\\s*(true|false|-?[0-9]+)");
    private static final List<String> CHIP_PROFILE_FILES =
            List.of(
                    "chip_nvidia_gp104.json",
                    "chip_nvidia_gp100.json",
                    "chip_nvidia_tu116.json",
                    "chip_nvidia_tu106.json");
    private static final GpuProfileRegistry DEFAULT_REGISTRY = loadFromClasspath();

    /**
     * Resolved hardware-specific micro-scatter, heavy-tile, and silicon tuning profile.
     *
     * @param resolutionScaleEnabled whether micro-quad thresholds scale with viewport area
     * @param microMaxPixelsBase base opaque micro-quad threshold (at 1080p for scaled IMR)
     * @param microCutoutMaxPixelsBase base cutout micro-quad threshold (at 1080p for scaled IMR)
     * @param microMaxPixelsCap hard cap on opaque micro-quad threshold
     * @param microCutoutMaxPixelsCap hard cap on cutout micro-quad threshold
     * @param heavyTileChunkQuads baseline heavy-tile split chunk threshold
     * @param fastHalfEnabled whether {@code fast_half} may map to {@code half} when {@code
     *     shaderFloat16} is supported
     * @param maxFusedShadingVgprs live driver VGPR cap for {@code DIRECT_FUSED} shading ({@code 64}
     *     on Pascal, {@code 96} on Turing+/RDNA2+)
     * @param defaultComputeUnits fallback SM/CU count when native Vulkan probing is unavailable
     * @param hasHardwareRtOrTensor whether the chip cluster carries hardware RT/Tensor units (e.g.
     *     TU106 vs TU116)
     * @param chipCluster matched chip cluster identifier (or {@code "generic"})
     */
    public record GpuProfile(
            boolean resolutionScaleEnabled,
            int microMaxPixelsBase,
            int microCutoutMaxPixelsBase,
            int microMaxPixelsCap,
            int microCutoutMaxPixelsCap,
            int heavyTileChunkQuads,
            boolean fastHalfEnabled,
            int maxFusedShadingVgprs,
            int defaultComputeUnits,
            boolean hasHardwareRtOrTensor,
            String chipCluster) {
        public GpuProfile {
            chipCluster = (chipCluster == null || chipCluster.isBlank()) ? "generic" : chipCluster;
        }

        /** Computes the resolution-aware opaque micro-quad threshold. */
        public int solveMicroMaxPixels(
                int viewportWidth, int viewportHeight, int computeUnits, GpuArchitectureTier tier) {
            if (!resolutionScaleEnabled) {
                if (tier == GpuArchitectureTier.TBDR && computeUnits >= 12) {
                    return Math.min(8, microMaxPixelsCap);
                }
                return microMaxPixelsBase;
            }
            if (viewportWidth <= 0 || viewportHeight <= 0) {
                return microMaxPixelsBase;
            }
            double scale = Math.sqrt(((double) viewportWidth * viewportHeight) / 2_073_600.0);
            int scaled = (int) Math.round(microMaxPixelsBase * scale);
            return Math.clamp(scaled, 8, microMaxPixelsCap);
        }

        /** Computes the resolution-aware cutout micro-quad threshold. */
        public int solveMicroCutoutMaxPixels(int viewportWidth, int viewportHeight) {
            if (!resolutionScaleEnabled || viewportWidth <= 0 || viewportHeight <= 0) {
                return microCutoutMaxPixelsBase;
            }
            double scale = Math.sqrt(((double) viewportWidth * viewportHeight) / 2_073_600.0);
            int scaled = (int) Math.round(microCutoutMaxPixelsBase * scale);
            return Math.clamp(scaled, 4, microCutoutMaxPixelsCap);
        }
    }

    private record ResolveKey(
            GpuArchitectureTier tier, int vendorId, int deviceId, String deviceName) {}

    private record LastResolved(
            GpuArchitectureTier tier,
            int vendorId,
            int deviceId,
            String deviceName,
            GpuProfile profile) {}

    private final Map<String, Map<String, Object>> layers;
    private final ConcurrentHashMap<ResolveKey, GpuProfile> resolvedCache =
            new ConcurrentHashMap<>();
    private volatile LastResolved lastResolved;

    private GpuProfileRegistry(Map<String, Map<String, Object>> layers) {
        this.layers = layers;
    }

    /** Returns the cached built-in classpath GPU profiles from {@code /gpu_profiles/*.json}. */
    public static GpuProfileRegistry loadDefault() {
        return DEFAULT_REGISTRY;
    }

    /** Returns the number of loaded chip-cluster JSON profile files (guarded {@code <= 12}). */
    public int chipProfileCount() {
        int count = 0;
        for (String chipFile : CHIP_PROFILE_FILES) {
            if (layers.containsKey(chipFile)) {
                count++;
            }
        }
        return count;
    }

    private static GpuProfileRegistry loadFromClasspath() {
        String[] baseNames = {
            "default.json",
            "tier_imr.json",
            "tier_tbdr.json",
            "vendor_nvidia.json",
            "vendor_amd.json",
            "vendor_intel.json",
            "arch_pascal.json",
            "arch_turing.json"
        };
        Map<String, Map<String, Object>> loaded = new HashMap<>();
        for (String name : baseNames) {
            Map<String, Object> parsed = loadJsonLayer(name, "default.json".equals(name));
            if (parsed != null) {
                loaded.put(name, parsed);
            }
        }
        for (String chipFile : CHIP_PROFILE_FILES) {
            Map<String, Object> parsed = loadJsonLayer(chipFile, false);
            if (parsed != null) {
                loaded.put(chipFile, parsed);
            }
        }
        return new GpuProfileRegistry(Map.copyOf(loaded));
    }

    /**
     * Resolves the cascaded {@link GpuProfile} for the given tier, PCI vendor ID, and device name.
     */
    public GpuProfile resolve(GpuArchitectureTier tier, int vendorId, String deviceName) {
        return resolve(tier, vendorId, 0, deviceName);
    }

    /**
     * Resolves the 5-level cascaded {@link GpuProfile} ({@code default -> tier -> vendor -> arch ->
     * chip}) distinguishing intra-generation silicon dies (e.g. {@code GP104} vs {@code GP100},
     * {@code TU116} vs {@code TU106}).
     *
     * @param tier classified GPU architecture tier
     * @param vendorId PCI vendor ID
     * @param deviceId PCI device ID ({@code 0} if unknown)
     * @param deviceName probed Vulkan device name
     * @return merged {@link GpuProfile}
     */
    public GpuProfile resolve(
            GpuArchitectureTier tier, int vendorId, int deviceId, String deviceName) {
        Objects.requireNonNull(tier, "tier");
        String normName = deviceName != null ? deviceName : "";
        LastResolved fast = this.lastResolved;
        if (fast != null
                && fast.tier == tier
                && fast.vendorId == vendorId
                && fast.deviceId == deviceId
                && fast.deviceName.equals(normName)) {
            return fast.profile;
        }
        ResolveKey key = new ResolveKey(tier, vendorId, deviceId, normName);
        GpuProfile profile =
                resolvedCache.computeIfAbsent(
                        key, k -> resolveUncached(k.tier, k.vendorId, k.deviceId, k.deviceName));
        this.lastResolved = new LastResolved(tier, vendorId, deviceId, normName, profile);
        return profile;
    }

    private GpuProfile resolveUncached(
            GpuArchitectureTier tier, int vendorId, int deviceId, String deviceName) {
        Map<String, Object> merged = new HashMap<>(layers.getOrDefault("default.json", Map.of()));
        String tierFile = tier == GpuArchitectureTier.TBDR ? "tier_tbdr.json" : "tier_imr.json";
        merged.putAll(layers.getOrDefault(tierFile, Map.of()));

        String vendorFile =
                switch (vendorId) {
                    case 0x10DE -> "vendor_nvidia.json";
                    case 0x1002 -> "vendor_amd.json";
                    case 0x8086 -> "vendor_intel.json";
                    default -> null;
                };
        if (vendorFile != null) {
            merged.putAll(layers.getOrDefault(vendorFile, Map.of()));
        }

        ArchAndChip archAndChip = classifyArchAndChip(vendorId, deviceId, deviceName);
        if (archAndChip.archFile != null) {
            merged.putAll(layers.getOrDefault(archAndChip.archFile, Map.of()));
        }
        if (archAndChip.chipFile != null) {
            merged.putAll(layers.getOrDefault(archAndChip.chipFile, Map.of()));
        }

        return new GpuProfile(
                Boolean.TRUE.equals(merged.get("resolutionScaleEnabled")),
                ((Number) merged.getOrDefault("microMaxPixelsBase", 16)).intValue(),
                ((Number) merged.getOrDefault("microCutoutMaxPixelsBase", 8)).intValue(),
                ((Number) merged.getOrDefault("microMaxPixelsCap", 16)).intValue(),
                ((Number) merged.getOrDefault("microCutoutMaxPixelsCap", 8)).intValue(),
                ((Number) merged.getOrDefault("heavyTileChunkQuads", 256)).intValue(),
                !Boolean.FALSE.equals(merged.get("fastHalfEnabled")),
                ((Number) merged.getOrDefault("maxFusedShadingVgprs", 96)).intValue(),
                ((Number) merged.getOrDefault("defaultComputeUnits", 0)).intValue(),
                Boolean.TRUE.equals(merged.get("hasHardwareRtOrTensor")),
                archAndChip.chipCluster);
    }

    private record ArchAndChip(String archFile, String chipFile, String chipCluster) {
        static final ArchAndChip GENERIC = new ArchAndChip(null, null, "generic");
    }

    private static ArchAndChip classifyArchAndChip(int vendorId, int deviceId, String deviceName) {
        if (vendorId != 0x10DE) {
            return ArchAndChip.GENERIC;
        }
        String lower = deviceName == null ? "" : deviceName.toLowerCase(Locale.ROOT);
        int dev = deviceId & 0xFFFF;

        // Pascal GP100 (sm_60: Tesla P100, 2:1 native FP16, no DP4A)
        if ((dev >= 0x15F0 && dev <= 0x15FF) || lower.contains("p100") || lower.contains("gp100")) {
            return new ArchAndChip("arch_pascal.json", "chip_nvidia_gp100.json", "nvidia_gp100");
        }
        // Consumer Pascal sm_61 family (GP102/GP104/GP106/GP107/GP108: 0x1B00..0x1D7F; excludes
        // Volta GV100 0x1D80..0x1DFF)
        if ((dev >= 0x1B00 && dev <= 0x1D7F)
                || lower.contains("gtx 10")
                || lower.contains("gp104")
                || lower.contains("gp102")
                || lower.contains("gp106")
                || lower.contains("gp107")
                || lower.contains("titan xp")
                || lower.contains("pascal")) {
            return new ArchAndChip("arch_pascal.json", "chip_nvidia_gp104.json", "nvidia_gp104");
        }
        // Turing TU117 (0x1F80..0x1FFF) & TU116 (0x2180..0x21FF); excludes Ampere GA100
        // (0x2000..0x20FF)
        if ((dev >= 0x1F80 && dev <= 0x1FFF)
                || (dev >= 0x2180 && dev <= 0x21FF)
                || lower.contains("gtx 16")
                || lower.contains("tu116")
                || lower.contains("tu117")) {
            return new ArchAndChip("arch_turing.json", "chip_nvidia_tu116.json", "nvidia_tu116");
        }
        // Turing TU102/TU104/TU106 (RTX 20xx: fast FP16 + DP4A + Tensor/RT cores)
        if ((dev >= 0x1E00 && dev <= 0x1F7F)
                || lower.contains("rtx 20")
                || lower.contains("tu106")
                || lower.contains("tu104")
                || lower.contains("tu102")
                || lower.contains("turing")) {
            return new ArchAndChip("arch_turing.json", "chip_nvidia_tu106.json", "nvidia_tu106");
        }
        return ArchAndChip.GENERIC;
    }

    private static Map<String, Object> loadJsonLayer(String fileName, boolean required) {
        try (InputStream in =
                GpuProfileRegistry.class.getResourceAsStream(RESOURCE_PREFIX + fileName)) {
            if (in == null) {
                if (required) {
                    throw new IllegalStateException(
                            "Missing required GPU profile resource: " + RESOURCE_PREFIX + fileName);
                }
                return null;
            }
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            Map<String, Object> map = new HashMap<>();
            Matcher m = ENTRY_PATTERN.matcher(json);
            while (m.find()) {
                String key = m.group(1);
                String raw = m.group(2);
                if ("true".equals(raw) || "false".equals(raw)) {
                    map.put(key, Boolean.parseBoolean(raw));
                } else {
                    map.put(key, Integer.parseInt(raw));
                }
            }
            return Map.copyOf(map);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read GPU profile resource: " + fileName, e);
        }
    }
}
