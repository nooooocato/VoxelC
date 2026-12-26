package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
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
 * Contract tests for Stage 1 Phase 3 Task 1: {@code 16B TileMeta}, {@code
 * passes/tile_classify.slang}, and {@code [numthreads(64, 1, 1)]} {@code swizzleQuad8x4(gtid)} +
 * {@code UNIFORM_VOXEL_PRIM} bypass in {@code blit_voxel.slang} and {@code blit_general.slang}.
 */
@Tag("contract")
final class TileClassifyAndSwizzleContractTest {

    private static final Path SHADERS_ROOT = Path.of("src/main/resources/assets/voxelc/shaders");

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
    void tileClassifyAndBlitPassesUseSwizzleQuad8x4AndUniformPrimBypass() throws IOException {
        Path classifyPath = SHADERS_ROOT.resolve("passes/tile_classify.slang");
        assertTrue(Files.exists(classifyPath), "passes/tile_classify.slang must exist");

        String classifySrc = Files.readString(classifyPath, StandardCharsets.UTF_8);
        String blitVoxelSrc =
                Files.readString(
                        SHADERS_ROOT.resolve("passes/blit_voxel.slang"), StandardCharsets.UTF_8);
        String blitGeneralSrc =
                Files.readString(
                        SHADERS_ROOT.resolve("passes/blit_general.slang"), StandardCharsets.UTF_8);

        assertTrue(
                classifySrc.contains("[numthreads(64, 1, 1)]")
                        && classifySrc.contains("swizzleQuad8x4("),
                "tile_classify.slang must use [numthreads(64, 1, 1)] and swizzleQuad8x4(gtid)");
        assertTrue(
                classifySrc.contains("groupshared uint g_Flags[16];")
                        && classifySrc.contains("groupshared uint g_MinRevZ[16];"),
                "tile_classify.slang groupshared arrays must hold up to 16 subgroups (safe down to subgroupSize = 4)");
        assertTrue(
                classifySrc.contains("TILE_META_FLAG_UNIFORM_VOXEL_PRIM"),
                "tile_classify.slang must classify UNIFORM_VOXEL_PRIM tiles");

        assertTrue(
                blitVoxelSrc.contains("[numthreads(64, 1, 1)]")
                        && blitVoxelSrc.contains("swizzleQuad8x4("),
                "blit_voxel.slang must use [numthreads(64, 1, 1)] and swizzleQuad8x4(gtid)");
        assertTrue(
                blitVoxelSrc.contains("isTileMetaUniformVoxel("),
                "blit_voxel.slang must bypass uVisBuffer read on UNIFORM_VOXEL_PRIM tiles");
        assertFalse(
                blitVoxelSrc.contains("groupshared ")
                        || blitVoxelSrc.contains("GroupMemoryBarrierWithGroupSync"),
                "Indirect blit_voxel.slang must require 0 B LDS and 0 workgroup barriers");

        assertTrue(
                blitGeneralSrc.contains("[numthreads(64, 1, 1)]")
                        && blitGeneralSrc.contains("swizzleQuad8x4("),
                "blit_general.slang must use [numthreads(64, 1, 1)] and swizzleQuad8x4(gtid)");
        assertTrue(
                blitGeneralSrc.contains("isTileMetaUniformGeneral("),
                "blit_general.slang must support UNIFORM_GENERAL_PRIM TileMeta bypass on World indirect path");
        assertTrue(
                blitGeneralSrc.contains("getGeneralDepthBiasTier(gq)"),
                "blit_general.slang uniformGeneralTile revZ reconstruction must preserve getGeneralDepthBiasTier(gq)");
    }

    @ParameterizedTest
    @CsvSource({
        "passes/tile_classify, tileClassifyMain",
        "passes/blit_voxel, blitVoxelMain",
        "passes/blit_general, blitGeneralMain"
    })
    void tileClassifyAndBlitPassesCompileWith16ByteTileMetaArrayStride(
            String moduleName, String entryPoint) {
        for (BackendProfile profile :
                new BackendProfile[] {
                    BackendProfile.IMR_SSBO_MINMAX, BackendProfile.BASELINE_SSBO
                }) {
            CompiledArtifact compiled =
                    compiler.compile(
                            CompileRequest.classpath(
                                    moduleName,
                                    entryPoint,
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15(
                                            Map.of(),
                                            BackendConfigGenerator.generateOverlay(profile))));
            byte[] spirv = compiled.bytecode();
            SpirvTestAssertions.assertValidSpirv(spirv);
            SpirvTestAssertions.assertSpirvVersionAtLeast(spirv, 1, 5);
            SpirvTestAssertions.assertStructArrayStride(spirv, "TileMeta", 16);
        }
    }
}
