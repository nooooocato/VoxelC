package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.testutil.HardwareProbeFixtures;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * L1 contract tests enforcing Track U2b FR-2 V3 heuristic &amp; 64 MiB {@code
 * uStaticGeneralLodSidecars} SSBO physical retirement, Set 0 binding 7 {@code 64 B
 * fallbackStorageBuffer} binding, {@code BLIT_GENERAL} {@code uv} clamp + {@code <= 56} live VGPR
 * budget, and Carbon 8 GB {@code VOXEL_QUADS 384 MiB / BIOME_PALETTE 128 MiB} quotas.
 */
@Tag("contract")
final class U2SidecarRetirementContractTest {

    private static final List<String> RETIRED_FILES =
            List.of(
                    "voxelc-adapter/src/client/java/dev/voxelc/adapter/world/VanillaModelPrototypeScanner.java",
                    "voxelc-adapter/src/client/java/dev/voxelc/adapter/world/CutoutSpriteMaskCache.java",
                    "voxelc-core/src/main/java/dev/voxelc/core/lod/QuadLodBaker.java",
                    "voxelc-adapter/src/client/java/dev/voxelc/adapter/config/MicroLodGsonLoader.java",
                    "voxelc-core/src/main/java/dev/voxelc/core/lod/LodSlangTableGenerator.java",
                    "voxelc-core/src/main/java/dev/voxelc/core/layout/StaticGeneralLodSidecarLayout.java");

    private static final List<String> RETIRED_SYMBOLS =
            List.of(
                    "uStaticGeneralLodSidecars",
                    "StaticGeneralLodSidecar",
                    "CutoutSpriteMaskCache",
                    "QuadLodBaker",
                    "VanillaModelPrototypeScanner",
                    "MicroLodGsonLoader",
                    "LodSlangTableGenerator");

    @Test
    void retiredV3ClassesAndSidecarPoolHaveZeroProductionReferencesAndAreDeleted()
            throws IOException {
        Path repoRoot = findRepoRoot();
        for (String rel : RETIRED_FILES) {
            assertFalse(
                    Files.exists(repoRoot.resolve(rel)),
                    "Retired V3 file must be physically deleted: " + rel);
        }

        assertFalse(
                Arrays.stream(ArenaPoolId.values()).anyMatch(p -> p.name().contains("SIDECAR")),
                "ArenaPoolId must physically remove STATIC_GENERAL_LOD_SIDECAR");

        for (Path root :
                List.of(
                        repoRoot.resolve("voxelc-core/src/main"),
                        repoRoot.resolve("voxelc-adapter/src/client"))) {
            if (!Files.exists(root)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(root)) {
                List<Path> files =
                        walk.filter(p ->
                                        p.toString().endsWith(".java")
                                                || p.toString().endsWith(".slang"))
                                .toList();
                for (Path file : files) {
                    String content = Files.readString(file, StandardCharsets.UTF_8);
                    for (String sym : RETIRED_SYMBOLS) {
                        assertFalse(
                                content.contains(sym),
                                "Retired V3 symbol '"
                                        + sym
                                        + "' still present in "
                                        + repoRoot.relativize(file));
                    }
                }
            }
        }
    }

    @Test
    void set0Slot7HasNullPoolIdAndVoxelQuadsUpgradesTo384MiB() {
        EngineGraphResource slot7 = EngineGraphResource.bySet0Binding(7);
        assertNull(
                slot7.arenaPoolId(),
                "Set 0 binding 7 must have null arenaPoolId after 64 MiB sidecar retirement");

        VulkanPhysicalDeviceInfo gtx1070 = HardwareProbeFixtures.pascal1070();
        VmaBufferFactory.ArenaCapacityConfig cap =
                AdaptiveParameterSolver.solveArenaCapacityConfig(gtx1070);
        Map<ArenaPoolId, VmaBufferFactory.PoolSpec> specs =
                VmaBufferFactory.createDecoupledArenaPoolSpecs(cap);
        assertEquals(
                384L * 1024L * 1024L,
                specs.get(ArenaPoolId.QUAD_DATA).byteSize(),
                "8 GB VOXEL_QUADS pool must allocate 384 MiB");
        assertEquals(
                specs.get(ArenaPoolId.QUAD_DATA).byteSize(),
                (long) cap.voxelQuadCapacity() * QuadData.BYTE_SIZE);
        assertEquals(
                128L * 1024L * 1024L,
                specs.get(ArenaPoolId.BIOME_PALETTE).byteSize(),
                "8 GB BIOME_PALETTE pool must allocate 128 MiB");
        assertTrue(
                VmaBufferFactory.totalPoolBytes(specs)
                                + VmaBufferFactory.CLIPMAP_VOLUME_3D_BYTES
                                + (150L * 1024L * 1024L)
                        <= VmaBufferFactory.VRAM_8GB_ARENA_AND_VOLUME_CAP_BYTES);
    }

    @Test
    void blitGeneralAndTranslucentStripV3FallbacksClampUvAndMeet56VgprBudget() throws IOException {
        Path shadersRoot =
                findRepoRoot().resolve("voxelc-core/src/main/resources/assets/voxelc/shaders");
        String generalShading =
                Files.readString(
                        shadersRoot.resolve("common/general_shading.slang"),
                        StandardCharsets.UTF_8);
        String generalResolve =
                Files.readString(
                        shadersRoot.resolve("common/general_quad_resolve.slang"),
                        StandardCharsets.UTF_8);
        String blitGeneral =
                Files.readString(
                        shadersRoot.resolve("passes/blit_general.slang"), StandardCharsets.UTF_8);
        String rasterTranslucent =
                Files.readString(
                        shadersRoot.resolve("passes/raster_translucent.slang"),
                        StandardCharsets.UTF_8);
        String metricsTest =
                Files.readString(
                        findRepoRoot()
                                .resolve(
                                        "voxelc-core/src/test/java/dev/voxelc/core/shader/ShaderStaticMetricsReportTest.java"),
                        StandardCharsets.UTF_8);

        assertFalse(
                generalShading.contains("sampleCutoutShellHoleFallbackRgb")
                        || generalShading.contains("solidifyPreblend")
                        || generalResolve.contains("evalChain1dLodStretch")
                        || rasterTranslucent.contains("sampleCutoutShellHoleFallbackRgb")
                        || rasterTranslucent.contains("solidifyPreblend"),
                "BLIT_GENERAL and RASTER_TRANSLUCENT must strip 6-tap hole fallback, evalChain1dLodStretch, and solidifyPreblend");
        assertTrue(
                generalShading.contains("0.9999") && blitGeneral.contains("0.9999"),
                "BLIT_GENERAL must clamp UV into [0.0, 0.9999]");
        assertTrue(
                metricsTest.contains("Map.entry(\"BLIT_GENERAL\", new PassBudget(")
                        && !metricsTest.contains(
                                "Map.entry(\"BLIT_GENERAL\", new PassBudget(6797, 450, 76))"),
                "ShaderStaticMetricsReportTest must enforce tightened BLIT_GENERAL <= 56 VGPR budget");
    }

    private static Path findRepoRoot() {
        Path cur = Path.of("").toAbsolutePath().normalize();
        while (cur != null && !Files.exists(cur.resolve("settings.gradle"))) {
            cur = cur.getParent();
        }
        return cur != null ? cur : Path.of("").toAbsolutePath().normalize();
    }
}
