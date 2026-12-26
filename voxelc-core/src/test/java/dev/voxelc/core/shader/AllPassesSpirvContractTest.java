package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.cache.GlslPostProcessor;
import dev.voxelc.compiler.inspect.SpirvInspector;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Contract tests verifying that all 11 VoxelC compute passes compile cleanly to SPIR-V 1.5, {@code
 * raster_larrabee.slang} compiles under both {@code USE_SHARED_INT64_ATOMICS=1} and {@code 0},
 * {@code resolve.slang} compiles to GLSL 460 with {@code _0} sampler suffixes stripped, and no
 * deleted V1 {@code phase1_test.slang} references exist (Spec 3.4, 5.3, 7).
 */
@Tag("contract")
final class AllPassesSpirvContractTest {

    private static final int SPIRV_OP_CAPABILITY = 17;
    private static final int SPIRV_CAPABILITY_FLOAT16 = 9;
    private static final int SPIRV_CAPABILITY_INT16 = 22;

    private static ShaderCompilerBackend compiler;
    private static byte[] baselineRasterSpirv;

    @BeforeAll
    static void setUp() {
        compiler = SharedTestShaderCompiler.backend();
        ShaderCompileOptions baselineOptions =
                ShaderCompileOptions.spirv15(
                        Map.of(
                                "USE_SHARED_INT64_ATOMICS", "0",
                                "RASTER_BATCH_SIZE", "8",
                                "HEAVY_TILE_CHUNK_QUADS", "256"));
        baselineRasterSpirv =
                compiler.compile(
                                CompileRequest.classpath(
                                        "passes/raster_larrabee",
                                        "rasterLarrabeeCutoutMain",
                                        ShaderStage.COMPUTE,
                                        baselineOptions))
                        .bytecode();
    }

    @AfterAll
    static void tearDown() {
        if (compiler != null) {
            compiler.close();
        }
    }

    @ParameterizedTest
    @CsvSource({
        "passes/clear, clearMain",
        "passes/quad_setup, quadSetupMain",
        "passes/quad_setup_general, quadSetupGeneralMain",
        "passes/quad_setup_dynamic, quadSetupDynamicMain",
        "passes/tile_prefix_sum, tilePrefixSumMain",
        "passes/tile_scatter, tileScatterMain",
        "passes/hiz_build_pass_a, hiZBuildPassAMain",
        "passes/hiz_build_pass_b, hiZBuildPassBMain",
        "passes/seed_vanilla_solid, seedVanillaSolidMain",
        "passes/blit_voxel, blitVoxelMain",
        "passes/blit_general, blitGeneralMain",
        "passes/debug_blit, debugBlitMain",
        "passes/raster_translucent, rasterTranslucentMain"
    })
    void compilesComputePassToSpirv15(String moduleName, String entryPoint) {
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                moduleName,
                                entryPoint,
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));

        byte[] spirv = compiled.bytecode();
        SpirvTestAssertions.assertValidSpirv(spirv);
        SpirvTestAssertions.assertSpirvVersionAtLeast(spirv, 1, 5);
        assertNoUnsupported16BitCapabilities(spirv, moduleName);
        Set<String> entryPoints = SpirvTestAssertions.extractEntryPointNames(spirv);
        assertFalse(entryPoints.isEmpty(), "SPIR-V OpEntryPoint missing for " + moduleName);
    }

    @Test
    void allComputePassesDeclareZeroUnsupported16BitCapabilities() {
        for (ComputePassId pass : ComputePassId.values()) {
            String moduleName =
                    pass.shaderPath().endsWith(".slang")
                            ? pass.shaderPath()
                                    .substring(0, pass.shaderPath().length() - ".slang".length())
                            : pass.shaderPath();
            CompiledArtifact compiled =
                    compiler.compile(
                            CompileRequest.classpath(
                                    moduleName,
                                    pass.entryPoint(),
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15(pass.compileMacros())));
            byte[] spirv = compiled.bytecode();
            SpirvTestAssertions.assertValidSpirv(spirv);
            assertNoUnsupported16BitCapabilities(spirv, pass.name());
        }
    }

    private static void assertNoUnsupported16BitCapabilities(byte[] spirv, String passName) {
        ByteBuffer buf = ByteBuffer.wrap(spirv).order(ByteOrder.LITTLE_ENDIAN);
        int wordCount = spirv.length / Integer.BYTES;
        int idx = 5;
        while (idx < wordCount) {
            int word0 = buf.getInt(idx * Integer.BYTES);
            int wc = word0 >>> 16;
            int opcode = word0 & 0xFFFF;
            if (opcode == SPIRV_OP_CAPABILITY && wc >= 2 && idx + 1 < wordCount) {
                int cap = buf.getInt((idx + 1) * Integer.BYTES);
                assertFalse(
                        cap == SPIRV_CAPABILITY_FLOAT16,
                        passName
                                + " SPIR-V must not declare OpCapability Float16 (cap 9; fails Vulkan 1.2 baseline / Pascal VVL)");
                assertFalse(
                        cap == SPIRV_CAPABILITY_INT16,
                        passName
                                + " SPIR-V must not declare OpCapability Int16 (cap 22; fails Vulkan 1.2 baseline / Pascal VVL)");
            }
            if (wc <= 0) {
                break;
            }
            idx += wc;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "1"})
    void compilesRasterLarrabeeUnderBothSharedInt64AtomicModes(String useSharedInt64Atomics) {
        ShaderCompileOptions options =
                ShaderCompileOptions.spirv15(
                        Map.of(
                                "USE_SHARED_INT64_ATOMICS", useSharedInt64Atomics,
                                "RASTER_BATCH_SIZE", "8",
                                "HEAVY_TILE_CHUNK_QUADS", "256"));

        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/raster_larrabee",
                                "rasterLarrabeeCutoutMain",
                                ShaderStage.COMPUTE,
                                options));

        byte[] spirv = compiled.bytecode();
        SpirvTestAssertions.assertValidSpirv(spirv);
        SpirvTestAssertions.assertSpirvVersionAtLeast(spirv, 1, 5);
        Set<String> entryPoints = SpirvTestAssertions.extractEntryPointNames(spirv);
        assertFalse(
                entryPoints.isEmpty(), "SPIR-V OpEntryPoint missing for passes/raster_larrabee");
        SpirvTestAssertions.assertStructArrayStride(spirv, "RasterQuad", 64);
        SpirvTestAssertions.assertStructArrayStride(spirv, "TileWorkItem", 16);
        SpirvTestAssertions.assertStructArrayStride(spirv, "MacroMaskHeader", 16);
        SpirvTestAssertions.assertNoWorkgroupAtomicUMax(spirv);
    }

    @ParameterizedTest
    @CsvSource({"8, 256, 0", "8, 256, 1", "12, 256, 0", "12, 512, 1", "16, 512, 1", "16, 512, 0"})
    void compilesRasterLarrabeeMacroMatrixWithIdenticalBindingsAndNoWorkgroupAtomics(
            String rasterBatchSize, String cutoutCompactCap, String useSharedInt64Atomics) {
        byte[] baselineSpirv = baselineRasterSpirv;

        ShaderCompileOptions variantOptions =
                ShaderCompileOptions.spirv15(
                        Map.of(
                                "RASTER_BATCH_SIZE", rasterBatchSize,
                                "CUTOUT_COMPACT_CAP", cutoutCompactCap,
                                "USE_SHARED_INT64_ATOMICS", useSharedInt64Atomics,
                                "HEAVY_TILE_CHUNK_QUADS", cutoutCompactCap));
        byte[] variantSpirv =
                compiler.compile(
                                CompileRequest.classpath(
                                        "passes/raster_larrabee",
                                        "rasterLarrabeeCutoutMain",
                                        ShaderStage.COMPUTE,
                                        variantOptions))
                        .bytecode();

        SpirvTestAssertions.assertValidSpirv(variantSpirv);
        SpirvTestAssertions.assertSpirvVersionAtLeast(variantSpirv, 1, 5);
        SpirvTestAssertions.assertStructArrayStride(variantSpirv, "RasterQuad", 64);
        SpirvTestAssertions.assertStructArrayStride(variantSpirv, "TileWorkItem", 16);
        SpirvTestAssertions.assertStructArrayStride(variantSpirv, "MacroMaskHeader", 16);
        assertEquals(
                SpirvTestAssertions.extractDescriptorBindings(baselineSpirv),
                SpirvTestAssertions.extractDescriptorBindings(variantSpirv),
                "Descriptor bindings must remain identical across macro variants");
        SpirvTestAssertions.assertNoWorkgroupAtomicUMax(variantSpirv);
    }

    @Test
    void compilesResolveShaderToGlsl460WithAndWithoutDepthAndStripsSuffixes() {
        String vertNoDepth =
                GlslPostProcessor.compileResolveGlsl460(
                        compiler, "vertexMain", ShaderStage.VERTEX, false);
        String fragNoDepth =
                GlslPostProcessor.compileResolveGlsl460(
                        compiler, "fragmentMain", ShaderStage.FRAGMENT, false);
        String fragWithDepth =
                GlslPostProcessor.compileResolveGlsl460(
                        compiler, "fragmentMain", ShaderStage.FRAGMENT, true);

        assertTrue(
                vertNoDepth.contains("#version 460"), "Expected GLSL 460 header in vertex shader");
        assertTrue(
                fragNoDepth.contains("#version 460"),
                "Expected GLSL 460 header in fragment shader");
        assertTrue(
                fragNoDepth.contains("InColorSampler"),
                "Expected InColorSampler in fragment shader");
        assertFalse(fragNoDepth.contains("InColorSampler_0"), "Slang _0 suffix must be stripped");
        assertFalse(
                fragNoDepth.contains("InDepthSampler"),
                "Depth sampler must be omitted when disabled");

        assertTrue(
                fragWithDepth.contains("InColorSampler"),
                "Expected InColorSampler with depth enabled");
        assertTrue(
                fragWithDepth.contains("InDepthSampler"),
                "Expected InDepthSampler with depth enabled");
        assertTrue(
                fragWithDepth.contains("gl_FragDepth"),
                "Expected gl_FragDepth write when depth enabled");
        assertFalse(fragWithDepth.contains("InColorSampler_0"), "Slang _0 suffix must be stripped");
        assertFalse(fragWithDepth.contains("InDepthSampler_0"), "Slang _0 suffix must be stripped");
    }

    @Test
    void seedVanillaSolidCompilesAndBlitPassesGateOnVanillaSolidFallbackFlag() throws IOException {
        CompiledArtifact seedArtifact =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/seed_vanilla_solid",
                                "seedVanillaSolidMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        byte[] seedSpirv = seedArtifact.bytecode();
        SpirvTestAssertions.assertValidSpirv(seedSpirv);
        SpirvTestAssertions.assertSpirvVersionAtLeast(seedSpirv, 1, 5);
        assertFalse(
                SpirvTestAssertions.extractEntryPointNames(seedSpirv).isEmpty(),
                "Expected SPIR-V OpEntryPoint in seed_vanilla_solid SPIR-V");

        ShaderReflection seedReflection = SpirvInspector.inspect(seedSpirv);
        Set<String> seedBindings =
                seedReflection.bindings().stream()
                        .map(b -> b.set() + ":" + b.binding() + ":" + b.name())
                        .collect(Collectors.toSet());
        assertTrue(
                seedBindings.contains("0:0:uFrame"), "seed_vanilla_solid must bind uFrame at 0:0");
        assertTrue(
                seedBindings.contains("1:0:uVanillaSolidColor"),
                "seed_vanilla_solid must bind uVanillaSolidColor at 1:0");
        assertTrue(
                seedBindings.contains("1:1:uVanillaSolidDepth"),
                "seed_vanilla_solid must bind uVanillaSolidDepth at 1:1");
        assertTrue(
                seedBindings.contains("1:2:uOutColor"),
                "seed_vanilla_solid must bind uOutColor at 1:2");
        assertTrue(
                seedBindings.contains("1:3:uOutDepth"),
                "seed_vanilla_solid must bind uOutDepth at 1:3");

        Path shadersRoot = Path.of("src/main/resources/assets/voxelc/shaders/passes");
        String blitVoxelSrc =
                Files.readString(shadersRoot.resolve("blit_voxel.slang"), StandardCharsets.UTF_8);
        String blitGeneralSrc =
                Files.readString(shadersRoot.resolve("blit_general.slang"), StandardCharsets.UTF_8);
        assertTrue(
                blitVoxelSrc.contains("FRAME_FLAG_VANILLA_SOLID_FALLBACK")
                        && blitVoxelSrc.contains("uOutDepth[pixelCoord]"),
                "blit_voxel.slang must gate writes on FRAME_FLAG_VANILLA_SOLID_FALLBACK against uOutDepth");
        assertTrue(
                blitGeneralSrc.contains("FRAME_FLAG_VANILLA_SOLID_FALLBACK")
                        && blitGeneralSrc.contains("uOutDepth[pixelCoord]"),
                "blit_general.slang must gate writes on FRAME_FLAG_VANILLA_SOLID_FALLBACK against uOutDepth");

        CompiledArtifact blitVoxelSpirv =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/blit_voxel",
                                "blitVoxelMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        CompiledArtifact blitGeneralSpirv =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/blit_general",
                                "blitGeneralMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(blitVoxelSpirv.bytecode());
        SpirvTestAssertions.assertValidSpirv(blitGeneralSpirv.bytecode());
    }

    @Test
    void shaderTreeContainsZeroDeletedV1Phase1TestReferences() throws IOException {
        Path shadersRoot = Path.of("src/main/resources/assets/voxelc/shaders");
        assertTrue(Files.isDirectory(shadersRoot), "Shader resource root must exist");
        assertFalse(
                Files.exists(shadersRoot.resolve("passes/phase1_test.slang")),
                "Deleted V1 phase1_test.slang must not exist");

        try (Stream<Path> walk = Files.walk(shadersRoot)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                assertFalse(
                        content.contains("phase1_test"),
                        "Unexpected V1 phase1_test reference in " + file);
                assertFalse(
                        content.contains("PHASE1_OVERLAY"),
                        "Unexpected V1 PHASE1_OVERLAY reference in " + file);
            }
        }
    }
}
