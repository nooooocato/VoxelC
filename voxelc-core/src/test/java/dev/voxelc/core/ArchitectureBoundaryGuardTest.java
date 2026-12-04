package dev.voxelc.core;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Enforces module boundary guardrails: {@code io.github.refux.slang} must be strictly confined to
 * {@code voxelc-shader-compiler} ({@code dev.voxelc.compiler.backend.refux}).
 */
class ArchitectureBoundaryGuardTest {

    private static final List<String> GUARDED_MODULES = List.of(
            "voxelc-api",
            "voxelc-texture",
            "voxelc-core",
            "voxelc-adapter",
            "voxelc-agent"
    );

    @Test
    void noRefuxSlangImportsOutsideShaderCompilerModule() throws IOException {
        Path repoRoot = findRepoRoot();
        List<String> violations = new ArrayList<>();

        for (String module : GUARDED_MODULES) {
            Path srcDir = repoRoot.resolve(module).resolve("src");
            if (!Files.isDirectory(srcDir)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(srcDir)) {
                for (Path file : walk.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".java"))
                        .toList()) {
                    if (file.getFileName().toString().equals("ArchitectureBoundaryGuardTest.java")) {
                        continue;
                    }
                    String content = Files.readString(file);
                    if (content.contains("io.github.refux.slang")) {
                        violations.add(repoRoot.relativize(file).toString().replace('\\', '/'));
                    }
                }
            }
        }

        assertTrue(violations.isEmpty(),
                "Found forbidden io.github.refux.slang references outside voxelc-shader-compiler: " + violations);
    }

    private static Path findRepoRoot() {
        Path dir = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 6 && dir != null; i++, dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("settings.gradle"))) {
                return dir;
            }
        }
        throw new IllegalStateException("Could not locate repository root");
    }
}
