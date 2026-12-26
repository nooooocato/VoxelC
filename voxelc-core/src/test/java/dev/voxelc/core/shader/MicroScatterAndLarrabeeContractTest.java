package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for Phase 2 of {@code cull_scatter_tile_opt_20261130}:
 *
 * <ul>
 *   <li>{@code quad_setup_common.slang} computes real screen coverage and thin-strip routing
 *       ({@code shouldMicroRasterize})
 *   <li>{@code quad_setup.slang} and {@code quad_setup_dynamic.slang} compile cleanly to SPIR-V 1.5
 *       with elevated {@code MICRO_MAX_PIXELS}
 *   <li>{@code raster_larrabee.slang} refreshes Early-Z every 2 batches ({@code (batchIdx & 1u) ==
 *       1u})
 * </ul>
 */
@Tag("contract")
final class MicroScatterAndLarrabeeContractTest {

    private static ShaderCompilerBackend compiler;

    @BeforeAll
    static void setUp() {
        compiler = SharedTestShaderCompiler.backend();
    }

    @AfterAll
    static void tearDown() {
        if (compiler != null) {
            compiler.close();
        }
    }

    @Test
    void quadSetupShadersCompileWithRealCoverageAndThinStripRouting() throws IOException {
        ShaderCompileOptions opts =
                ShaderCompileOptions.spirv15(
                        Map.of(
                                "MICRO_MAX_PIXELS", "36",
                                "MICRO_CUTOUT_MAX_PIXELS", "16"));

        CompiledArtifact quadSetup =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup", "quadSetupMain", ShaderStage.COMPUTE, opts));
        SpirvTestAssertions.assertValidSpirv(quadSetup.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(quadSetup.bytecode(), 1, 5);

        CompiledArtifact quadSetupDyn =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup_dynamic",
                                "quadSetupDynamicMain",
                                ShaderStage.COMPUTE,
                                opts));
        SpirvTestAssertions.assertValidSpirv(quadSetupDyn.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(quadSetupDyn.bytecode(), 1, 5);

        String commonSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/quad_clip_homography.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                commonSrc.contains("shouldMicroRasterize"),
                "quad_clip_homography.slang must expose shouldMicroRasterize for real-area + thin-strip routing");
        assertTrue(
                commonSrc.contains("min(rectW, rectH) <= 2u"),
                "shouldMicroRasterize must detect thin strips with min(rectW, rectH) <= 2u");
        assertTrue(
                commonSrc.contains("min(maxPixels * 2u, 48u)"),
                "shouldMicroRasterize must enforce tightened thin-strip AABB cap min(maxPixels * 2u, 48u)");

        String setupSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                setupSrc.contains("shouldMicroRasterize("),
                "quad_setup.slang must route micro-quads via shouldMicroRasterize");

        String setupDynSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/quad_setup_dynamic.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                setupDynSrc.contains("shouldMicroRasterize("),
                "quad_setup_dynamic.slang must route micro-quads via shouldMicroRasterize");
    }

    @Test
    void rasterLarrabeeCompilesWithTightenedEarlyZRefreshInterval() throws IOException {
        CompiledArtifact larrabee =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/raster_larrabee",
                                "rasterLarrabeeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(larrabee.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(larrabee.bytecode(), 1, 5);

        String larrabeeSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/raster_larrabee.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                larrabeeSrc.contains("(batchIdx & 1u) == 1u"),
                "raster_larrabee.slang must refresh Early-Z every 2 batches ((batchIdx & 1u) == 1u)");
    }
}
