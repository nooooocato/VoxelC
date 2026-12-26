package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for Phase 1 of {@code hiz_occlusion_culling_20261129}:
 *
 * <ul>
 *   <li>{@code tile_prefix_sum.slang} emits conditional Phase 2 Hi-Z indirect dispatch args into
 *       {@code uIndirectArgs[4u + m]}
 *   <li>{@code quad_setup.slang} compiles with conservative <=4x4 Hi-Z sampling and unchanged
 *       descriptor bindings
 *   <li>Pure-Java verification of conservative <=4x4 mip selection across odd viewport {@code
 *       1920x1009}
 * </ul>
 */
@Tag("contract")
final class HiZPhase2AndPrecisionContractTest {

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
    void tilePrefixSumCompilesAndEmitsPhase2HiZIndirectArgs() throws IOException {
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/tile_prefix_sum",
                                "tilePrefixSumMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        byte[] spirv = compiled.bytecode();
        SpirvTestAssertions.assertValidSpirv(spirv);
        SpirvTestAssertions.assertSpirvVersionAtLeast(spirv, 1, 5);
        Set<String> expectedBindings =
                Stream.concat(Stream.of("0:0"), IntStream.rangeClosed(0, 9).mapToObj(b -> "1:" + b))
                        .collect(Collectors.toUnmodifiableSet());
        assertEquals(expectedBindings, SpirvTestAssertions.extractDescriptorBindings(spirv));

        String src =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/tile_prefix_sum.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                src.contains("DIAG_HIZ_RESURRECTED_SECTIONS"),
                "tile_prefix_sum.slang must check DIAG_HIZ_RESURRECTED_SECTIONS for conditional Phase 2 Hi-Z rebuild");
        assertTrue(
                src.contains("indirectArgs[4u]"),
                "tile_prefix_sum.slang must populate uIndirectArgs[4u] for indirect Phase 2 Hi-Z Pass A dispatch");
        assertTrue(
                src.contains("indirectArgs[5u]"),
                "tile_prefix_sum.slang must populate uIndirectArgs[5u] for indirect Phase 2 Hi-Z Pass B dispatch");
    }

    @Test
    void quadSetupCompilesWithConservative4x4HiZSampling() throws IOException {
        CompiledArtifact compiledVoxel =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup",
                                "quadSetupMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        byte[] spirvVoxel = compiledVoxel.bytecode();
        SpirvTestAssertions.assertValidSpirv(spirvVoxel);
        SpirvTestAssertions.assertSpirvVersionAtLeast(spirvVoxel, 1, 5);
        Set<String> expectedVoxelBindings =
                Stream.concat(
                                Stream.of("0:0", "0:3", "0:5", "0:7", "0:8"),
                                IntStream.rangeClosed(0, 9).mapToObj(b -> "1:" + b))
                        .collect(Collectors.toUnmodifiableSet());
        assertEquals(
                expectedVoxelBindings, SpirvTestAssertions.extractDescriptorBindings(spirvVoxel));

        CompiledArtifact compiledGeneral =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup_general",
                                "quadSetupGeneralMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        byte[] spirvGeneral = compiledGeneral.bytecode();
        SpirvTestAssertions.assertValidSpirv(spirvGeneral);
        SpirvTestAssertions.assertSpirvVersionAtLeast(spirvGeneral, 1, 5);
        Set<String> expectedGeneralBindings =
                Stream.of(
                                Stream.of("0:0", "0:3", "0:6", "0:7", "0:8"),
                                IntStream.rangeClosed(0, 9).mapToObj(b -> "1:" + b))
                        .flatMap(s -> s)
                        .collect(Collectors.toUnmodifiableSet());
        assertEquals(
                expectedGeneralBindings,
                SpirvTestAssertions.extractDescriptorBindings(spirvGeneral));

        String backendIfacesSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/backend_interfaces.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                backendIfacesSrc.contains("tx1 - tx0") && backendIfacesSrc.contains("ty1 - ty0"),
                "backend_interfaces.slang must implement conservative <=4x4 texel span selection");
    }

    @Test
    void conservative4x4MipSelectionBoundsHoldForOddViewport() {
        int width = 1920;
        int height = 1009;
        ViewportSizing sizing = ViewportSizing.compute(width, height, 2_097_152, 2_097_152);
        int mipCount = sizing.hiZMipCount();

        int[][] rects = {
            {0, 0, 0, 0},
            {10, 10, 13, 13},
            {10, 10, 14, 14},
            {15, 15, 22, 22},
            {100, 200, 355, 411},
            {0, 0, width - 1, height - 1},
            {1917, 1005, 1919, 1008}
        };

        for (int[] r : rects) {
            int minX = r[0];
            int minY = r[1];
            int maxX = r[2];
            int maxY = r[3];

            int extentX = Math.max(maxX - minX + 1, 1);
            int extentY = Math.max(maxY - minY + 1, 1);
            int maxDim = Math.max(extentX, extentY);
            int m =
                    Math.clamp(
                            (int) Math.ceil(Math.log(maxDim) / Math.log(2.0)) - 2, 0, mipCount - 1);

            int mipW = Math.max(1, width >> m);
            int mipH = Math.max(1, height >> m);
            int tx0 = Math.min(minX >> m, mipW - 1);
            int tx1 = Math.min(maxX >> m, mipW - 1);
            int ty0 = Math.min(minY >> m, mipH - 1);
            int ty1 = Math.min(maxY >> m, mipH - 1);

            if ((tx1 - tx0) > 3 || (ty1 - ty0) > 3) {
                m = Math.min(m + 1, mipCount - 1);
                mipW = Math.max(1, width >> m);
                mipH = Math.max(1, height >> m);
                tx0 = Math.min(minX >> m, mipW - 1);
                tx1 = Math.min(maxX >> m, mipW - 1);
                ty0 = Math.min(minY >> m, mipH - 1);
                ty1 = Math.min(maxY >> m, mipH - 1);
            }

            assertTrue(m >= 0 && m < mipCount);
            assertTrue((tx1 - tx0) <= 3, "tx span exceeded 4 texels at mip " + m);
            assertTrue((ty1 - ty0) <= 3, "ty span exceeded 4 texels at mip " + m);
            assertTrue(tx0 >= 0 && tx1 < mipW && ty0 >= 0 && ty1 < mipH);
        }
    }
}
