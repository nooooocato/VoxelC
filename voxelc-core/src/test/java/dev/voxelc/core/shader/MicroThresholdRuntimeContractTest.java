package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * FR-1 compile-contract test: {@code quad_setup} and {@code quad_setup_dynamic} must read the
 * micro-quad thresholds from {@code FrameUniforms.binAndDebug.z} at runtime instead of baking
 * {@code MICRO_MAX_PIXELS}/{@code MICRO_CUTOUT_MAX_PIXELS} into the SPIR-V.
 *
 * <p>Why this matters: the thresholds depend on viewport size, so a compile-time constant forced a
 * full 12-pass recompile on every window resize. Once they are runtime reads, the same SPIR-V is
 * valid for every resolution and the startup pre-warm is a 100% cache hit.
 */
@Tag("contract")
final class MicroThresholdRuntimeContractTest {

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
    void quadSetupCompilesWithoutMicroThresholdMacros() {
        CompiledArtifact compiled =
                compileWithoutThresholdMacros("passes/quad_setup", "quadSetupMain");
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        assertNonEmpty(compiled);
    }

    @Test
    void quadSetupDynamicCompilesWithoutMicroThresholdMacros() {
        CompiledArtifact compiled =
                compileWithoutThresholdMacros("passes/quad_setup_dynamic", "quadSetupDynamicMain");
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        assertNonEmpty(compiled);
    }

    @Test
    void shaderSourcesNoLongerReferenceCompileTimeMicroThresholdConstants() {
        String config = readResource("assets/voxelc/shaders/common/config.slang");
        assertFalse(
                config.contains("kMicroMaxPixels"),
                "kMicroMaxPixels must not exist as a compile-time constant (FR-1)");
        assertFalse(
                config.contains("kMicroCutoutMaxPixels"),
                "kMicroCutoutMaxPixels must not exist as a compile-time constant (FR-1)");
        assertFalse(
                config.contains("#define MICRO_MAX_PIXELS"),
                "MICRO_MAX_PIXELS must not survive as a default macro (FR-1)");
        assertFalse(
                config.contains("#define MICRO_CUTOUT_MAX_PIXELS"),
                "MICRO_CUTOUT_MAX_PIXELS must not survive as a default macro (FR-1)");

        String quadSetup = readResource("assets/voxelc/shaders/passes/quad_setup.slang");
        assertFalse(
                quadSetup.contains("kMicroMaxPixels"),
                "quad_setup must read the threshold from FrameUniforms at runtime");
        assertFalse(
                quadSetup.contains("kMicroCutoutMaxPixels"),
                "quad_setup must read the cutout threshold from FrameUniforms at runtime");
        assertTrue(
                quadSetup.contains("decodeMicroMaxPixels("),
                "quad_setup must decode the runtime threshold from the frame uniform");

        String quadSetupGeneral =
                readResource("assets/voxelc/shaders/passes/quad_setup_general.slang");
        assertFalse(
                quadSetupGeneral.contains("kMicroMaxPixels"),
                "quad_setup_general must read the threshold from FrameUniforms at runtime");
        assertFalse(
                quadSetupGeneral.contains("kMicroCutoutMaxPixels"),
                "quad_setup_general must read the cutout threshold from FrameUniforms at runtime");
        assertTrue(
                quadSetupGeneral.contains("decodeMicroMaxPixels(")
                        && quadSetupGeneral.contains("decodeMicroCutoutMaxPixels("),
                "quad_setup_general must decode the runtime thresholds from the frame uniform");

        String quadSetupDynamic =
                readResource("assets/voxelc/shaders/passes/quad_setup_dynamic.slang");
        assertFalse(
                quadSetupDynamic.contains("kMicroMaxPixels"),
                "quad_setup_dynamic must read the threshold from FrameUniforms at runtime");
        assertFalse(
                quadSetupDynamic.contains("kMicroCutoutMaxPixels"),
                "quad_setup_dynamic must read the cutout threshold from FrameUniforms at runtime");
        assertTrue(
                quadSetupDynamic.contains("decodeMicroMaxPixels(")
                        && quadSetupDynamic.contains("decodeMicroCutoutMaxPixels("),
                "quad_setup_dynamic must decode the runtime thresholds from the frame uniform");
        assertFalse(
                quadSetupDynamic.contains("let frame = uFrame;"),
                "quad_setup_dynamic must read uFrame directly via ConstantBuffer LDC rather than copying FrameUniforms by value");
        assertFalse(
                quadSetupDynamic.contains("frame.camRelViewProj"),
                "quad_setup_dynamic must invoke the ConstantBuffer<FrameUniforms> preSetupClipQuad LDC overload");
    }

    @Test
    void runtimeFlagAccessorsExistInQuadSetupCommonForBothPasses() {
        String common = readResource("assets/voxelc/shaders/common/quad_clip_homography.slang");
        assertTrue(
                common.contains("decodeMicroMaxPixels"),
                "quad_clip_homography.slang must expose a runtime microMaxPixels accessor");
        assertTrue(
                common.contains("decodeMicroCutoutMaxPixels"),
                "quad_clip_homography.slang must expose a runtime microCutoutMaxPixels accessor");
        assertTrue(
                common.contains("tuningParams"),
                "the accessors must read FrameUniforms.tuningParams");

        String v2Types = readResource("assets/voxelc/shaders/common/v2_types.slang");
        assertTrue(
                v2Types.contains("tuningParams"),
                "FrameUniforms must declare the tuningParams vec4");
        assertTrue(
                v2Types.contains("336 Bytes"),
                "the FrameUniforms size comment must match the 336-byte layout (272B + prevCamRelViewProj)");
    }

    private static CompiledArtifact compileWithoutThresholdMacros(
            String module, String entryPoint) {
        // Deliberately omit MICRO_MAX_PIXELS / MICRO_CUTOUT_MAX_PIXELS: after FR-1 they must not be
        // required to produce a valid pipeline.
        Map<String, String> macros =
                Map.of(
                        "RASTER_BATCH_SIZE", "8",
                        "TRANSLUCENT_BATCH_SIZE", "4",
                        "HEAVY_TILE_CHUNK_QUADS", "256",
                        "CUTOUT_COMPACT_CAP", "256",
                        "ENABLE_CUTOUT_ALPHA_MASK", "1",
                        "USE_SHARED_INT64_ATOMICS", "0",
                        "USE_SAMPLER_FILTER_MINMAX", "0",
                        "USE_FAST_HALF", "0");
        return compiler.compile(
                CompileRequest.classpath(
                        module, entryPoint, null, ShaderCompileOptions.spirv15(macros)));
    }

    private static void assertNonEmpty(CompiledArtifact compiled) {
        assertTrue(compiled.bytecode().length > 0, "compiled SPIR-V must not be empty");
    }

    private static String readResource(String path) {
        try (var stream =
                MicroThresholdRuntimeContractTest.class
                        .getClassLoader()
                        .getResourceAsStream(path)) {
            if (stream == null) {
                throw new IllegalStateException("Missing classpath resource: " + path);
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read " + path, e);
        }
    }
}
