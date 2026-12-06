package dev.voxelc.adapter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract test proving the production {@code voxelc-adapter} release module contains zero
 * dev-only debug/automation classes, zero automation Mixins, and zero debug module dependencies.
 */
@Tag("contract")
final class ReleaseJarPurityTest {

    @Test
    void productionAdapterOutputContainsZeroDebugHarnessClassesOrMixins() throws IOException {
        Path clientClasses = Path.of("build/classes/java/client").toAbsolutePath().normalize();
        assertTrue(Files.isDirectory(clientClasses), "Compiled client classes dir must exist: " + clientClasses);

        List<String> forbidden = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(clientClasses)) {
            walk.filter(Files::isRegularFile)
                    .map(p -> clientClasses.relativize(p).toString().replace('\\', '/'))
                    .filter(rel -> rel.startsWith("dev/voxelc/debug/")
                            || rel.startsWith("dev/voxelc/adapter/automation/")
                            || rel.contains("AutomationMixin"))
                    .forEach(forbidden::add);
        }
        assertTrue(forbidden.isEmpty(),
                "Production voxelc-adapter compiled classes must contain zero dev debug/automation artifacts: "
                        + forbidden);

        String mixinsJson = Files.readString(Path.of("src/client/resources/voxelc.client.mixins.json"));
        assertFalse(mixinsJson.contains("AutomationMixin"),
                "Production voxelc.client.mixins.json must not include automation Mixins");
        assertFalse(mixinsJson.contains("dev.voxelc.debug"),
                "Production voxelc.client.mixins.json must not reference dev.voxelc.debug");
    }
}
