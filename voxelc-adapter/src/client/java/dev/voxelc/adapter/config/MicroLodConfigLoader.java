package dev.voxelc.adapter.config;

import dev.voxelc.core.layout.LodProfileLayout;
import dev.voxelc.core.lod.MicroLodConfig;
import dev.voxelc.core.lod.MicroLodConfigParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Two-tier Micro-LOD JSON configuration loader and live holder:
 * <ol>
 *   <li>Base presets from resource packs ({@code assets/voxelc/lod_profiles/*.json}).</li>
 *   <li>Highest-priority user override file ({@code config/voxelc_micro_lod.json}).</li>
 * </ol>
 */
public final class MicroLodConfigLoader {

    private static final Logger LOG = LoggerFactory.getLogger(MicroLodConfigLoader.class);

    /** Default user override config path relative to the game directory. */
    public static final String USER_CONFIG_RELATIVE_PATH = "config/voxelc_micro_lod.json";

    private static final MicroLodConfigLoader SHARED = new MicroLodConfigLoader();

    private final AtomicReference<MicroLodConfig> activeConfig =
            new AtomicReference<>(MicroLodConfig.defaults());
    private final AtomicReference<LodProfileLayout.LodProfileGpu[]> activeGpuTable =
            new AtomicReference<>(MicroLodConfig.defaults().compileGpuTable());

    /** Result of reloading two-tier JSON config layers. */
    public record ReloadResult(MicroLodConfig config, boolean requiresRemesh) {
    }

    /** Returns the process-wide shared Micro-LOD config loader. */
    public static MicroLodConfigLoader shared() {
        return SHARED;
    }

    /** Returns the currently active immutable {@link MicroLodConfig}. */
    public MicroLodConfig activeConfig() {
        return activeConfig.get();
    }

    /** Returns the precompiled 16-entry GPU {@link LodProfileLayout.LodProfileGpu} table. */
    public LodProfileLayout.LodProfileGpu[] activeGpuTable() {
        return activeGpuTable.get();
    }

    /**
     * Reloads configuration from built-in defaults -> resource-pack JSON overlays (in order) ->
     * optional user config file at {@code userConfigPath}.
     *
     * @param resourcePackOverlays raw JSON strings loaded from {@code assets/voxelc/lod_profiles/*.json}
     * @param userConfigPath       optional path to {@code config/voxelc_micro_lod.json}
     * @return {@link ReloadResult} indicating whether CPU section remesh is required
     */
    public ReloadResult reload(List<String> resourcePackOverlays, Path userConfigPath) {
        MicroLodConfig merged = MicroLodConfig.defaults();
        if (resourcePackOverlays != null) {
            for (String json : resourcePackOverlays) {
                merged = tryApplyOverlay(merged, json, "resource-pack overlay");
            }
        }
        if (userConfigPath != null && Files.isRegularFile(userConfigPath)) {
            try {
                String userJson = Files.readString(userConfigPath, StandardCharsets.UTF_8);
                merged = tryApplyOverlay(merged, userJson, userConfigPath.toString());
            } catch (IOException e) {
                LOG.warn("Failed to read Micro-LOD user config {}: {}", userConfigPath, e.getMessage());
            }
        }
        MicroLodConfig previous = activeConfig.getAndSet(merged);
        activeGpuTable.set(merged.compileGpuTable());
        boolean requiresRemesh = previous.requiresRemeshComparedTo(merged);
        return new ReloadResult(merged, requiresRemesh);
    }

    /**
     * Reloads Micro-LOD configuration from the live Minecraft client's active resource packs
     * ({@code assets/voxelc/lod_profiles/*.json}) and user override file
     * ({@code <gameDir>/config/voxelc_micro_lod.json}). Safe to invoke in headless/test runs.
     */
    public ReloadResult reloadFromClient() {
        List<String> overlays = new ArrayList<>();
        Path userConfigPath = null;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null) {
                if (mc.gameDirectory != null) {
                    userConfigPath = mc.gameDirectory.toPath().resolve(USER_CONFIG_RELATIVE_PATH);
                }
                if (mc.getResourceManager() != null) {
                    Map<Identifier, Resource> resources = mc.getResourceManager().listResources(
                            "lod_profiles",
                            id -> "voxelc".equals(id.getNamespace()) && id.getPath().endsWith(".json"));
                    resources.entrySet().stream()
                            .sorted(Comparator.comparing(e -> e.getKey().getPath()))
                            .forEach(entry -> {
                                try (InputStream in = entry.getValue().open()) {
                                    overlays.add(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                                } catch (IOException e) {
                                    LOG.warn("Failed to read Micro-LOD resource {}: {}", entry.getKey(), e.getMessage());
                                }
                            });
                }
            }
        } catch (Throwable ignored) {
            // Headless unit test or early bootstrap before Minecraft client singleton is initialized.
        }
        return reload(overlays, userConfigPath);
    }

    private static MicroLodConfig tryApplyOverlay(MicroLodConfig base, String json, String sourceLabel) {
        if (json == null || json.isBlank()) {
            return base;
        }
        try {
            return base.merge(MicroLodConfigParser.parseOverlay(json));
        } catch (IllegalArgumentException e) {
            LOG.warn("Ignoring invalid Micro-LOD JSON from {}: {}", sourceLabel, e.getMessage());
            return base;
        }
    }
}
