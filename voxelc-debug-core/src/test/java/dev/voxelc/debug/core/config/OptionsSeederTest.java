package dev.voxelc.debug.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("fast")
final class OptionsSeederTest {

    @Test
    void createsSafeDefaultsWhenOptionsTxtMissing(@TempDir Path tempDir) throws Exception {
        Path options = tempDir.resolve("run/options.txt");
        OptionsSeeder.seed(options, false);

        assertTrue(Files.isRegularFile(options));
        List<String> lines = Files.readAllLines(options, StandardCharsets.UTF_8);
        assertEquals(
                List.of(
                        "onboardAccessibility:false",
                        "preferredGraphicsBackend:\"vulkan\"",
                        "pauseOnLostFocus:false",
                        "maxFps:120",
                        "enableVsync:false"),
                lines);
    }

    @Test
    void preservesUserSettingsAndOnlyFillsMissingWhenAutomationDisabled(@TempDir Path tempDir)
            throws Exception {
        Path options = tempDir.resolve("options.txt");
        List<String> initial =
                List.of(
                        "lang:zh_cn",
                        "maxFps:144",
                        "key_key.jump:key.keyboard.space",
                        "resourcePacks:[\"vanilla\",\"programmer_art\"]");
        Files.write(options, initial, StandardCharsets.UTF_8);

        OptionsSeeder.seed(options, false);
        List<String> afterMissingFill = Files.readAllLines(options, StandardCharsets.UTF_8);
        assertEquals(
                List.of(
                        "lang:zh_cn",
                        "maxFps:144",
                        "key_key.jump:key.keyboard.space",
                        "resourcePacks:[\"vanilla\",\"programmer_art\"]",
                        "onboardAccessibility:false",
                        "preferredGraphicsBackend:\"vulkan\""),
                afterMissingFill);

        // Existing values when automation=false are preserved untouched
        List<String> userCustom =
                List.of(
                        "lang:ja_jp",
                        "maxFps:90",
                        "onboardAccessibility:true",
                        "preferredGraphicsBackend:\"opengl\"");
        Files.write(options, userCustom, StandardCharsets.UTF_8);
        OptionsSeeder.seed(options, false);
        assertEquals(userCustom, Files.readAllLines(options, StandardCharsets.UTF_8));
    }

    @Test
    void automationForcesSkipOnboardingAndVulkanWithoutClobberingUserSettings(@TempDir Path tempDir)
            throws Exception {
        Path options = tempDir.resolve("options.txt");
        Files.write(
                options,
                List.of(
                        "lang:zh_cn",
                        "maxFps:165",
                        "enableVsync:true",
                        "key_key.forward:key.keyboard.w",
                        "resourcePacks:[\"vanilla\",\"custom_pack\"]",
                        "onboardAccessibility:true",
                        "preferredGraphicsBackend:\"opengl\""),
                StandardCharsets.UTF_8);

        OptionsSeeder.seed(options, true);
        List<String> result = Files.readAllLines(options, StandardCharsets.UTF_8);
        assertEquals(
                List.of(
                        "lang:zh_cn",
                        "maxFps:165",
                        "enableVsync:true",
                        "key_key.forward:key.keyboard.w",
                        "resourcePacks:[\"vanilla\",\"custom_pack\"]",
                        "onboardAccessibility:false",
                        "preferredGraphicsBackend:\"vulkan\""),
                result);
    }
}
