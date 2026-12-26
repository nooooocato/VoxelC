package dev.voxelc.debug.core.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Pure-JDK pre-launch helper ensuring clean {@code voxelc-adapter/run/options.txt} environments
 * skip Minecraft 26.3's accessibility/language onboarding, select Vulkan, and start with a sensible
 * 120 FPS default without clobbering existing user preferences (language, keybinds, resource packs,
 * or {@code maxFps}).
 */
public final class OptionsSeeder {

    private static final String KEY_ONBOARD = "onboardAccessibility";
    private static final String KEY_BACKEND = "preferredGraphicsBackend";
    private static final String DEFAULT_ONBOARD_LINE = "onboardAccessibility:false";
    private static final String DEFAULT_BACKEND_LINE = "preferredGraphicsBackend:\"vulkan\"";

    private static final List<String> FRESH_DEFAULTS =
            List.of(
                    DEFAULT_ONBOARD_LINE,
                    DEFAULT_BACKEND_LINE,
                    "pauseOnLostFocus:false",
                    "maxFps:120",
                    "enableVsync:false");

    private OptionsSeeder() {}

    /**
     * Seeds or repairs {@code optionsPath} prior to Minecraft client launch.
     *
     * @param optionsPath path to {@code options.txt}
     * @param automationEnabled {@code true} when {@code -Dvoxelc.automation=true} is active
     * @throws IOException if creating or updating {@code options.txt} fails
     */
    public static void seed(Path optionsPath, boolean automationEnabled) throws IOException {
        Objects.requireNonNull(optionsPath, "optionsPath");
        if (!Files.exists(optionsPath)) {
            Path parent = optionsPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(optionsPath, FRESH_DEFAULTS, StandardCharsets.UTF_8);
            return;
        }

        List<String> existing = Files.readAllLines(optionsPath, StandardCharsets.UTF_8);
        List<String> updated = new ArrayList<>(existing.size() + 2);
        boolean seenOnboard = false;
        boolean seenBackend = false;
        boolean changed = false;

        for (String line : existing) {
            if (startsWithKey(line, KEY_ONBOARD)) {
                seenOnboard = true;
                String val = line.substring(KEY_ONBOARD.length() + 1).trim();
                if (automationEnabled && !"false".equalsIgnoreCase(val)) {
                    updated.add(DEFAULT_ONBOARD_LINE);
                    changed = true;
                } else {
                    updated.add(line);
                }
            } else if (startsWithKey(line, KEY_BACKEND)) {
                seenBackend = true;
                String val = line.substring(KEY_BACKEND.length() + 1).trim();
                boolean isVulkan =
                        "\"vulkan\"".equalsIgnoreCase(val) || "vulkan".equalsIgnoreCase(val);
                if (automationEnabled && !isVulkan) {
                    updated.add(DEFAULT_BACKEND_LINE);
                    changed = true;
                } else {
                    updated.add(line);
                }
            } else {
                updated.add(line);
            }
        }

        if (!seenOnboard) {
            updated.add(DEFAULT_ONBOARD_LINE);
            changed = true;
        }
        if (!seenBackend) {
            updated.add(DEFAULT_BACKEND_LINE);
            changed = true;
        }

        if (changed) {
            Files.write(optionsPath, updated, StandardCharsets.UTF_8);
        }
    }

    private static boolean startsWithKey(String line, String key) {
        return line.startsWith(key)
                && line.length() > key.length()
                && line.charAt(key.length()) == ':';
    }
}
