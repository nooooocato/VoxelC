package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Mechanical Law-5 anti-bonsai cleanup &amp; Phase-3 regression contract verifying {@code 0}
 * remaining references in production sources ({@code voxelc-core/src/main} and {@code
 * voxelc-adapter/src/client}) to deleted Micro-LOD v3 / 3-shell / 5-bucket legacy symbols.
 */
@Tag("contract")
final class Law5BonsaiCleanupContractTest {

    private static final List<String> FORBIDDEN_SYMBOLS =
            List.of(
                    // Phase 4b Law-5 deletions
                    "LodProfileLayout",
                    "LodProfileGpu",
                    "lod_profile_table.slang",
                    "LodRuleSpec",
                    "LodRuleCompiler",
                    "CompiledLodTable",
                    "LodGlobalTuning",
                    "stream1SurvivalBucket",
                    "computeShellDepthField",
                    "isSolidBackedOverlay",
                    "volumetricFaceDepth",
                    "STATIC_CULL_MIN_DEPTH",
                    "erodeForestThreeShells",
                    "inferBlockPrototype",
                    "MutableQuadSoa",
                    "classifyAndBucketQuads",
                    "shouldCullThinFilament",
                    "shouldCullGlassInnerFace",
                    "isShallowReliefBacked",
                    // Phase 3 regression guard (must stay absent)
                    "VanillaModelPrototypeScanner",
                    "CutoutSpriteMaskCache",
                    "QuadLodBaker",
                    "MicroLodGsonLoader",
                    "LodSlangTableGenerator");

    @Test
    void zeroLegacyMicroLodV3AndLaw5SymbolsRemainInProductionCodeAndShaders() throws IOException {
        Path repoRoot = findRepoRoot();
        List<Path> roots =
                List.of(
                        repoRoot.resolve("voxelc-core/src/main"),
                        repoRoot.resolve("voxelc-adapter/src/client"));

        List<String> violations = new ArrayList<>();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(root)) {
                List<Path> files =
                        walk.filter(Files::isRegularFile)
                                .filter(p -> {
                                    String name = p.getFileName().toString();
                                    return name.endsWith(".java") || name.endsWith(".slang");
                                })
                                .sorted()
                                .toList();
                for (Path file : files) {
                    String content = Files.readString(file, StandardCharsets.UTF_8);
                    String rel = repoRoot.relativize(file).toString().replace('\\', '/');
                    for (String sym : FORBIDDEN_SYMBOLS) {
                        if (content.contains(sym)) {
                            violations.add(rel + " -> " + sym);
                        }
                    }
                }
            }
        }

        assertTrue(
                violations.isEmpty(),
                "Law-5 bonsai cleanup / Phase-3 regression violations found in production sources:\n  - "
                        + String.join("\n  - ", violations));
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
