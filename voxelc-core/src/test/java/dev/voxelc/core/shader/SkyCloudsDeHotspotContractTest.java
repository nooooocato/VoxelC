package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for Stage 1 Phase 4 Task 2 ({@code ENV_SKY_CLOUDS} de-hotspotting):
 *
 * <ul>
 *   <li>Zero {@code NonUniformResourceIndex} on uniform {@code sky.texSlots} in {@code
 *       sky_and_clouds.slang} (and zero {@code NonUniform} decoration in compiled SPIR-V)
 *   <li>Zero integer modulo {@code %} in {@code sampleCloudCellSolid} (and zero {@code
 *       OpSRem}/{@code OpUMod}/{@code OpSMod} in compiled SPIR-V), replaced by hoisted {@code
 *       invTexDim} FMA relying on forced {@code nearestRepeat}
 * </ul>
 */
@Tag("contract")
final class SkyCloudsDeHotspotContractTest {

    private static final Path SKY_SHADER =
            Path.of("src/main/resources/assets/voxelc/shaders/passes/sky_and_clouds.slang");

    private static final int OP_DECORATE = 71;
    private static final int OP_UMOD = 138;
    private static final int OP_SREM = 139;
    private static final int OP_SMOD = 141;
    private static final int DECORATION_NON_UNIFORM = 5300;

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
    void skyAndCloudsRemovesNonUniformResourceIndexAndCloudDdaModulo() throws IOException {
        String src = Files.readString(SKY_SHADER, StandardCharsets.UTF_8);

        assertFalse(
                src.contains("NonUniformResourceIndex("),
                "sky_and_clouds.slang must not wrap dispatch-uniform sky.texSlots in NonUniformResourceIndex(...)");
        assertTrue(
                src.contains("g_Textures[slot].SampleLevel("),
                "sky_and_clouds.slang must index g_Textures[slot] directly for uniform sky.texSlots");
        assertTrue(
                src.contains("float2 invTexDim = rcp("),
                "marchCloudLayer must hoist invTexDim = rcp(...) out of the 128-step cloud DDA");
        assertTrue(
                src.contains("(float2(cellCoord) + 0.5) * invTexDim"),
                "sampleCloudCellSolid must compute cloud UV via single invTexDim FMA relying on hardware REPEAT");

        int sampleStart = src.indexOf("bool sampleCloudCellSolid(");
        int sampleEnd = src.indexOf("float3 perspectiveDivideSafe(", sampleStart);
        assertTrue(
                sampleStart >= 0 && sampleEnd > sampleStart,
                "Could not locate sampleCloudCellSolid");
        String sampleFn = src.substring(sampleStart, sampleEnd);
        assertFalse(
                sampleFn.contains("%"),
                "sampleCloudCellSolid must contain zero integer modulo (%) instructions");
    }

    @Test
    void compiledSkyAndCloudsSpirvHasZeroModuloAndZeroNonUniformDecoration() {
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/sky_and_clouds",
                                "skyAndCloudsMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15(Map.of())));
        byte[] spirv = compiled.bytecode();
        SpirvTestAssertions.assertValidSpirv(spirv);
        SpirvTestAssertions.assertSpirvVersionAtLeast(spirv, 1, 5);

        ByteBuffer buf = ByteBuffer.wrap(spirv).order(ByteOrder.LITTLE_ENDIAN);
        int wordCount = spirv.length / 4;
        int moduloCount = 0;
        int nonUniformCount = 0;
        int idx = 5;
        while (idx < wordCount) {
            int header = buf.getInt(idx * 4);
            int op = header & 0xFFFF;
            int len = header >>> 16;
            if (len <= 0) {
                break;
            }
            if (op == OP_UMOD || op == OP_SREM || op == OP_SMOD) {
                moduloCount++;
            } else if (op == OP_DECORATE
                    && len >= 3
                    && buf.getInt((idx + 2) * 4) == DECORATION_NON_UNIFORM) {
                nonUniformCount++;
            }
            idx += len;
        }
        assertEquals(
                0,
                moduloCount,
                "Compiled ENV_SKY_CLOUDS SPIR-V must emit 0 OpUMod/OpSRem/OpSMod instructions");
        assertEquals(
                0,
                nonUniformCount,
                "Compiled ENV_SKY_CLOUDS SPIR-V must emit 0 NonUniform decorations for dispatch-uniform sky.texSlots");
    }
}
