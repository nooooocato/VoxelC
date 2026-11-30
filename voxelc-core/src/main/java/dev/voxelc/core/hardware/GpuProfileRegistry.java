package dev.voxelc.core.hardware;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Composable classpath JSON GPU Profile loader implementing the cascade:
 * {@code default -> tier (imr/tbdr) -> vendor -> arch/device}.
 */
public final class GpuProfileRegistry {

    private static final String RESOURCE_PREFIX = "/gpu_profiles/";
    private static final Pattern ENTRY_PATTERN =
            Pattern.compile("\"([a-zA-Z0-9_]+)\"\\s*:\\s*(true|false|-?[0-9]+)");
    private static final GpuProfileRegistry DEFAULT_REGISTRY = loadFromClasspath();

    /**
     * Resolved hardware-specific micro-scatter and heavy-tile profile.
     *
     * @param resolutionScaleEnabled   whether micro-quad thresholds scale with viewport area
     * @param microMaxPixelsBase       base opaque micro-quad threshold (at 1080p for scaled IMR)
     * @param microCutoutMaxPixelsBase base cutout micro-quad threshold (at 1080p for scaled IMR)
     * @param microMaxPixelsCap        hard cap on opaque micro-quad threshold
     * @param microCutoutMaxPixelsCap  hard cap on cutout micro-quad threshold
     * @param heavyTileChunkQuads      baseline heavy-tile split chunk threshold
     * @param fastHalfEnabled          whether {@code fast_half} may map to {@code half} when {@code shaderFloat16} is supported
     */
    public record GpuProfile(
            boolean resolutionScaleEnabled,
            int microMaxPixelsBase,
            int microCutoutMaxPixelsBase,
            int microMaxPixelsCap,
            int microCutoutMaxPixelsCap,
            int heavyTileChunkQuads,
            boolean fastHalfEnabled
    ) {
        public GpuProfile(
                boolean resolutionScaleEnabled,
                int microMaxPixelsBase,
                int microCutoutMaxPixelsBase,
                int microMaxPixelsCap,
                int microCutoutMaxPixelsCap,
                int heavyTileChunkQuads
        ) {
            this(
                    resolutionScaleEnabled, microMaxPixelsBase, microCutoutMaxPixelsBase,
                    microMaxPixelsCap, microCutoutMaxPixelsCap, heavyTileChunkQuads, true
            );
        }
        /** Computes the resolution-aware opaque and cutout micro-quad thresholds. */
        public int solveMicroMaxPixels(int viewportWidth, int viewportHeight, int computeUnits, GpuArchitectureTier tier) {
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

    private final Map<String, Map<String, Object>> layers;

    private GpuProfileRegistry(Map<String, Map<String, Object>> layers) {
        this.layers = layers;
    }

    /** Returns the cached built-in classpath GPU profiles from {@code /gpu_profiles/*.json}. */
    public static GpuProfileRegistry loadDefault() {
        return DEFAULT_REGISTRY;
    }

    private static GpuProfileRegistry loadFromClasspath() {
        String[] names = {
                "default.json",
                "tier_imr.json",
                "tier_tbdr.json",
                "vendor_nvidia.json",
                "vendor_amd.json",
                "vendor_intel.json",
                "arch_pascal.json"
        };
        Map<String, Map<String, Object>> loaded = new HashMap<>();
        for (String name : names) {
            Map<String, Object> parsed = loadJsonLayer(name, "default.json".equals(name));
            if (parsed != null) {
                loaded.put(name, parsed);
            }
        }
        return new GpuProfileRegistry(Map.copyOf(loaded));
    }

    /**
     * Resolves the cascaded {@link GpuProfile} for the given tier, PCI vendor ID, and device name.
     *
     * @param tier       classified GPU architecture tier
     * @param vendorId   PCI vendor ID
     * @param deviceName probed Vulkan device name
     * @return merged {@link GpuProfile}
     */
    public GpuProfile resolve(GpuArchitectureTier tier, int vendorId, String deviceName) {
        Objects.requireNonNull(tier, "tier");
        Map<String, Object> merged = new HashMap<>(layers.getOrDefault("default.json", Map.of()));
        String tierFile = tier == GpuArchitectureTier.TBDR ? "tier_tbdr.json" : "tier_imr.json";
        merged.putAll(layers.getOrDefault(tierFile, Map.of()));

        String vendorFile = switch (vendorId) {
            case 0x10DE -> "vendor_nvidia.json";
            case 0x1002 -> "vendor_amd.json";
            case 0x8086 -> "vendor_intel.json";
            default -> null;
        };
        if (vendorFile != null) {
            merged.putAll(layers.getOrDefault(vendorFile, Map.of()));
        }

        String lowerName = deviceName == null ? "" : deviceName.toLowerCase(Locale.ROOT);
        if (vendorId == 0x10DE && (lowerName.contains("gtx 10") || lowerName.contains("pascal"))) {
            merged.putAll(layers.getOrDefault("arch_pascal.json", Map.of()));
        }

        return new GpuProfile(
                Boolean.TRUE.equals(merged.get("resolutionScaleEnabled")),
                ((Number) merged.getOrDefault("microMaxPixelsBase", 16)).intValue(),
                ((Number) merged.getOrDefault("microCutoutMaxPixelsBase", 8)).intValue(),
                ((Number) merged.getOrDefault("microMaxPixelsCap", 16)).intValue(),
                ((Number) merged.getOrDefault("microCutoutMaxPixelsCap", 8)).intValue(),
                ((Number) merged.getOrDefault("heavyTileChunkQuads", 256)).intValue(),
                !Boolean.FALSE.equals(merged.get("fastHalfEnabled"))
        );
    }

    private static Map<String, Object> loadJsonLayer(String fileName, boolean required) {
        try (InputStream in = GpuProfileRegistry.class.getResourceAsStream(RESOURCE_PREFIX + fileName)) {
            if (in == null) {
                if (required) {
                    throw new IllegalStateException("Missing required GPU profile resource: " + RESOURCE_PREFIX + fileName);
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
