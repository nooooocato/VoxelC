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
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for Phase 1 of {@code quad_phase2_translucent_opt_20261130}:
 *
 * <ul>
 *   <li>{@code quad_math.slang} exports {@code isScreenRectOccludedByHiZ2x2} (<=4-tap 2x2 Hi-Z)
 *   <li>{@code quad_setup.slang} runs pre-homography Hi-Z culling before {@code finalizeClipQuad}
 *       and aggregates counters via Wave intrinsics
 *   <li>{@code tile_prefix_sum.slang} and {@code tile_scatter.slang} skip Phase-2 Bin-1 re-scatter
 *       when {@code uSetupCountBuf[2] == 0u}
 * </ul>
 */
@Tag("contract")
final class QuadSetupAndPhase2OptContractTest {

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
    void quadMathExports2x2HiZTestAndMipBoundsHold() throws IOException {
        String quadMathSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/quad_math.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                quadMathSrc.contains("public bool isScreenRectOccludedByHiZ2x2("),
                "quad_math.slang must export isScreenRectOccludedByHiZ2x2");

        int width = 1920;
        int height = 1009;
        ViewportSizing sizing = ViewportSizing.compute(width, height, 2_097_152, 2_097_152);
        int mipCount = sizing.hiZMipCount();
        int[][] rects = {
            {0, 0, 0, 0},
            {10, 10, 11, 11},
            {10, 10, 12, 12},
            {100, 200, 355, 411},
            {1917, 1005, 1919, 1008}
        };
        for (int[] r : rects) {
            int extentX = Math.max(r[2] - r[0] + 1, 1);
            int extentY = Math.max(r[3] - r[1] + 1, 1);
            int maxDim = Math.max(extentX, extentY);
            int m =
                    Math.clamp(
                            (int) Math.ceil(Math.log(maxDim) / Math.log(2.0)) - 1, 0, mipCount - 1);
            int mipW = Math.max(1, width >> m);
            int mipH = Math.max(1, height >> m);
            int tx0 = Math.min(r[0] >> m, mipW - 1);
            int tx1 = Math.min(r[2] >> m, mipW - 1);
            int ty0 = Math.min(r[1] >> m, mipH - 1);
            int ty1 = Math.min(r[3] >> m, mipH - 1);
            if ((tx1 - tx0) > 1 || (ty1 - ty0) > 1) {
                m = Math.min(m + 1, mipCount - 1);
                mipW = Math.max(1, width >> m);
                mipH = Math.max(1, height >> m);
                tx0 = Math.min(r[0] >> m, mipW - 1);
                tx1 = Math.min(r[2] >> m, mipW - 1);
                ty0 = Math.min(r[1] >> m, mipH - 1);
                ty1 = Math.min(r[3] >> m, mipH - 1);
            }
            assertTrue((tx1 - tx0) <= 1, "2x2 Hi-Z tx span exceeded 2 texels at mip " + m);
            assertTrue((ty1 - ty0) <= 1, "2x2 Hi-Z ty span exceeded 2 texels at mip " + m);
        }
    }

    @Test
    void quadSetupRunsPreHomography2x2HiZAndWaveAggregation() throws IOException {
        String clipSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/quad_clip_homography.slang"),
                        StandardCharsets.UTF_8);
        String commonSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/quad_setup_common.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                clipSrc.contains("public PreClipQuad preSetupClipQuad("),
                "quad_clip_homography.slang must export preSetupClipQuad");
        assertTrue(
                clipSrc.contains("public ClipSetupResult finalizeClipQuad("),
                "quad_clip_homography.slang must export finalizeClipQuad");
        assertTrue(
                commonSrc.contains("WaveActiveCountBits") && commonSrc.contains("WaveActiveSum"),
                "quad_setup_common.slang must aggregate setup and diag counters via Wave intrinsics");

        assertTrue(
                clipSrc.contains("isScreenRectOccludedByHiZ2x2"),
                "quad_clip_homography.slang must use isScreenRectOccludedByHiZ2x2 for shared per-quad Hi-Z culling");
        String quadSetupSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                        StandardCharsets.UTF_8);
        int hizIdx = quadSetupSrc.indexOf("tryCullQuadByHiZ(");
        int finalizeIdx = quadSetupSrc.indexOf("finalizeClipQuad");
        assertTrue(
                hizIdx >= 0 && finalizeIdx > hizIdx,
                "quad_setup.slang must run tryCullQuadByHiZ before finalizeClipQuad*");

        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup",
                                "quadSetupMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
    }

    @Test
    void selectivePhase2SkipsBin1RescatterWhenZeroBin1QuadsResurrect() throws IOException {
        ViewportSizing sizing = ViewportSizing.compute(1920, 1009, 2_097_152, 2_097_152);
        assertEquals(
                24L,
                sizing.setupCountBufBytes(),
                "setupCountBufBytes must reserve 6 uints (24B) including Phase-2 Bin-1 and micro-cutout flags");

        String prefixSumSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/tile_prefix_sum.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                prefixSumSrc.contains("uSetupCountBuf[2]"),
                "tile_prefix_sum.slang must check uSetupCountBuf[2] for Phase-2 Bin-1 resurrections");

        String scatterSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/tile_scatter.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                scatterSrc.contains("uSetupCountBuf[2]"),
                "tile_scatter.slang must check uSetupCountBuf[2] to skip Phase-1 Bin-1 re-scatter");

        CompiledArtifact prefixSum =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/tile_prefix_sum",
                                "tilePrefixSumMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(prefixSum.bytecode());
        CompiledArtifact scatter =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/tile_scatter",
                                "tileScatterMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(scatter.bytecode());
    }

    @Test
    void quadSetupUsesSectionBasisProjectionWithFallbackSwitchAndSixDirBucketing()
            throws IOException {
        String configSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/config.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                configSrc.contains("USE_SECTION_BASIS_PROJECTION")
                        && configSrc.contains("kUseSectionBasisProjection"),
                "config.slang must expose USE_SECTION_BASIS_PROJECTION / kUseSectionBasisProjection toggle");

        String clipSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/quad_clip_homography.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                clipSrc.contains("public PreClipQuad preSetupClipQuadFromBasis("),
                "quad_clip_homography.slang must export preSetupClipQuadFromBasis");

        String quadSetupSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                quadSetupSrc.contains("kUseSectionBasisProjection"),
                "quad_setup.slang must guard basis projection with kUseSectionBasisProjection");
        assertTrue(
                quadSetupSrc.contains("preSetupClipQuadFromBasis("),
                "quad_setup.slang must evaluate per-quad clip corners via 3-FMA preSetupClipQuadFromBasis");
        assertTrue(
                quadSetupSrc.contains("voxelDirEnd01")
                        && quadSetupSrc.contains("voxelDirEnd23")
                        && quadSetupSrc.contains("voxelDirEnd45"),
                "quad_setup.slang must consume SectionMeta 6-direction cumulative bucket bounds");

        CompiledArtifact defaultCompiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup",
                                "quadSetupMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(defaultCompiled.bytecode());

        CompiledArtifact fallbackCompiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup",
                                "quadSetupMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15(
                                        Map.of("USE_SECTION_BASIS_PROJECTION", "0"))));
        SpirvTestAssertions.assertValidSpirv(fallbackCompiled.bytecode());
        assertTrue(
                defaultCompiled.bytecode().length != fallbackCompiled.bytecode().length,
                "USE_SECTION_BASIS_PROJECTION=0 must compile distinct fallback SPIR-V");
    }
}
