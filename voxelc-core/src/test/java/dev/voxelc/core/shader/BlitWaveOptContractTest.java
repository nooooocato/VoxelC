package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertFalse;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Contract tests for Route A Phase 1 ({@code blit_general.slang} and {@code blit_voxel.slang}):
 *
 * <ul>
 *   <li>SPIR-V 1.5 compilation across all {@code USE_VIS_R64_IMAGE} and {@code USE_FAST_HALF} macro
 *       combinations
 *   <li>{@code blit_general.slang} {@code WaveActiveAnyTrue} empty-wave early exit
 *   <li>{@code blit_general.slang} {@code WaveActiveAllEqual(primId)} + {@code WaveReadLaneFirst}
 *       aggregation
 * </ul>
 */
@Tag("contract")
final class BlitWaveOptContractTest {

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

    @ParameterizedTest
    @CsvSource({
        "passes/blit_general, blitGeneralMain, 0, 0",
        "passes/blit_general, blitGeneralMain, 0, 1",
        "passes/blit_general, blitGeneralMain, 1, 0",
        "passes/blit_general, blitGeneralMain, 1, 1",
        "passes/blit_voxel, blitVoxelMain, 0, 0",
        "passes/blit_voxel, blitVoxelMain, 0, 1",
        "passes/blit_voxel, blitVoxelMain, 1, 0",
        "passes/blit_voxel, blitVoxelMain, 1, 1"
    })
    void blitPassesCompileUnderVisImageAndFastHalfVariants(
            String moduleName, String entryPoint, String useVisR64Image, String useFastHalf) {
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                moduleName,
                                entryPoint,
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15(
                                        Map.of(
                                                "USE_VIS_R64_IMAGE", useVisR64Image,
                                                "USE_FAST_HALF", useFastHalf))));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }

    @Test
    void blitGeneralUsesWaveActiveAnyTrueEarlyOutBeforeResolve() throws IOException {
        String src =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/blit_general.slang"),
                        StandardCharsets.UTF_8);
        int waveAnyIdx = src.indexOf("WaveActiveAnyTrue(");
        int resolveIdx = src.indexOf("resolveGeneralQuadAndInvH(");
        assertTrue(
                waveAnyIdx >= 0,
                "blit_general.slang must use WaveActiveAnyTrue(...) to skip empty waves");
        assertTrue(
                resolveIdx > waveAnyIdx,
                "blit_general.slang must perform WaveActiveAnyTrue(...) early-out before resolveGeneralQuadAndInvH(...)");
    }

    @Test
    void blitGeneralUsesWaveActiveAllEqualAndWaveReadLaneFirstForResolve() throws IOException {
        String src =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/blit_general.slang"),
                        StandardCharsets.UTF_8);
        String resolveSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/general_quad_resolve.slang"),
                        StandardCharsets.UTF_8);
        int waveAllEqIdx =
                src.indexOf("WaveActiveAllEqual(payload40.x) && WaveActiveAllEqual(payload40.y)");
        int waveBroadcastIdx = src.indexOf("waveBroadcastResolvedQuad(");
        int resolveIdx = src.indexOf("resolveGeneralQuadAndInvH(");
        assertTrue(
                waveAllEqIdx >= 0,
                "blit_general.slang must aggregate uniform-payload40 waves via WaveActiveAllEqual(payload40.x) && WaveActiveAllEqual(payload40.y)");
        assertTrue(
                waveBroadcastIdx > waveAllEqIdx,
                "blit_general.slang must broadcast resolved GeneralQuad/invH via waveBroadcastResolvedQuad(...)");
        assertTrue(
                resolveSrc.contains("waveBroadcastResolvedQuad")
                        && resolveSrc.contains("WaveReadLaneFirst("),
                "general_quad_resolve.slang must implement waveBroadcastResolvedQuad via WaveReadLaneFirst(...)");
        assertTrue(
                resolveIdx > waveAllEqIdx,
                "resolveGeneralQuadAndInvH(...) must be guarded by WaveActiveAllEqual(payload40.x) && WaveActiveAllEqual(payload40.y)");
    }

    @Test
    void blitVoxelUsesWaveCoalesced3x3LightGridSampling() throws IOException {
        String src =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"),
                        StandardCharsets.UTF_8);
        int uniformVoxelIdx = src.indexOf("WaveActiveAllEqual(packedLocalVoxel)");
        int sample3x3Idx = src.indexOf("sampleLightGrid3x3(");
        int readFirstClIdx = src.indexOf("WaveReadLaneFirst(cL)");
        assertTrue(
                uniformVoxelIdx >= 0,
                "blit_voxel.slang must detect wave-uniform localVoxel via WaveActiveAllEqual(packedLocalVoxel)");
        assertTrue(
                sample3x3Idx >= 0,
                "blit_voxel.slang must factor 3x3 LightGrid fetch into sampleLightGrid3x3(...)");
        assertTrue(
                readFirstClIdx > uniformVoxelIdx,
                "blit_voxel.slang must broadcast coalesced 3x3 LightGrid values via WaveReadLaneFirst(...)");
        assertTrue(
                src.contains("evalBSpline3x3RowAccum("),
                "blit_voxel.slang must stream-accumulate 3x3 LightGrid B-spline weights row-by-row to stay <= 64 VGPRs");
    }

    @Test
    void blitPassesBypassLightGridOnUniformLightOrFallbackSlot() throws IOException {
        String voxelSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                voxelSrc.contains("sectionHasUniformLight(") && voxelSrc.contains("0xFFFFFFFFu"),
                "blit_voxel.slang must check sectionHasUniformLight(meta) and lightGridSlot == 0xFFFFFFFFu");
        assertTrue(
                voxelSrc.contains(
                        "max(unpackUniformLightCoords(lightGridSlot), float2(selfEmit, 0.0))"),
                "blit_voxel.slang UNIFORM_LIGHT fast path must preserve selfEmit floor");
        assertTrue(
                voxelSrc.contains("getMaterialLightEmission("),
                "blit_voxel.slang must read selfEmit from MaterialEntry.flags instead of LightGrid solid cells");
        assertFalse(
                voxelSrc.contains("sampleLightGrid(uLightGridWords, lightGridSlot, localVoxel)"),
                "blit_voxel.slang must not sample LightGrid for solid selfEmit");

        String resolveSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/general_quad_resolve.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                resolveSrc.contains("sectionHasUniformLight(")
                        && resolveSrc.contains("0xFFFFFFFFu"),
                "general_quad_resolve.slang (blit_general / raster_translucent) must bypass LightGrid on uniform light or fallback slot");
    }
}
