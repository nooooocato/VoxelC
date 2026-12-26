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
import dev.voxelc.compiler.inspect.SpirvInspector;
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
 * Verifies Phase 2 Dual-Tier Slang sampling helpers ({@code sampleTieredColor*} / {@code
 * sampleTieredAlpha*}), {@code ANIM_FLAG_LAYER_MODE} interpolation, {@code Sampler2DArray} SPIR-V
 * 1.5 image emission, and single-call shading (zero double-inlining).
 */
@Tag("contract")
final class DualTierSamplingAndAnimContractTest {

    private static final int OP_TYPE_IMAGE = 25;
    private static final int DIM_2D = 1;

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
    void blitVoxelBlitGeneralAndTranslucentEmitBoth2DAnd2DArrayImageTypes() {
        String[][] passes = {
            {"passes/blit_voxel", "blitVoxelMain"},
            {"passes/blit_general", "blitGeneralMain"},
            {"passes/raster_translucent", "rasterTranslucentMain"}
        };
        for (String[] pass : passes) {
            CompiledArtifact compiled =
                    compiler.compile(
                            CompileRequest.classpath(
                                    pass[0],
                                    pass[1],
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15(Map.of())));
            byte[] spirv = compiled.bytecode();
            SpirvTestAssertions.assertValidSpirv(spirv);
            SpirvTestAssertions.assertSpirvVersionAtLeast(spirv, 1, 5);
            assertTrue(
                    hasOpTypeImage2D(spirv, true),
                    pass[0] + " must emit OpTypeImage Dim=2D Arrayed=1 for Tier A g_ColorArrays");
            assertTrue(
                    hasOpTypeImage2D(spirv, false),
                    pass[0]
                            + " must emit OpTypeImage Dim=2D Arrayed=0 for Tier B g_Textures/uBlockAtlas");
        }
    }

    @Test
    void alphaTieredSamplingAndLayerModeAnimHelpersCompileCleanlyToSpirv15() {
        String probe =
                """
                import common.v2_types;
                import common.material_eval;

                [[vk::binding(0, 0)]] StructuredBuffer<DynamicAnimFrame> uAnim;
                [[vk::binding(1, 0)]] Sampler2D<float4> uBlockAtlas;
                [[vk::binding(2, 0)]] RWStructuredBuffer<float> uOut;
                [[vk::binding(0, 1)]] Sampler2D<float4> g_Textures[];
                [[vk::binding(1, 1)]] Sampler2DArray<float4> g_ColorArrays[];
                [[vk::binding(2, 1)]] Sampler2DArray<float> g_AlphaArrays[];

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void probeAlphaMain(uint3 tid : SV_DispatchThreadID)
                {
                    let h = packTierAHandle(2u, 5u);
                    let a0 = sampleTieredAlphaGrad(
                        h, h, 1u, uAnim, uBlockAtlas, g_Textures, g_ColorArrays, g_AlphaArrays,
                        float2(0.5, 0.5), float2(0.01, 0.0), float2(0.0, 0.01),
                        float2(0.5, 0.5), float2(0.01, 0.0), float2(0.0, 0.01));
                    let a1 = sampleTieredAlphaLevel(
                        ALPHA_HANDLE_NONE, h, 1u, uAnim, uBlockAtlas, g_Textures, g_ColorArrays, g_AlphaArrays,
                        float2(0.5, 0.5), float2(0.5, 0.5), 1.0);
                    let a2 = sampleTieredAlphaGrad(
                        ALPHA_HANDLE_NONE, packTierBHandle(7u), 1u, uAnim, uBlockAtlas, g_Textures, g_ColorArrays, g_AlphaArrays,
                        float2(0.5, 0.5), float2(0.01, 0.0), float2(0.0, 0.01),
                        float2(0.5, 0.5), float2(0.01, 0.0), float2(0.0, 0.01));
                    uOut[0] = a0 + a1 + a2;
                }
                """;
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.inline(
                                "probe_alpha_tier",
                                probe,
                                "probeAlphaMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15(Map.of())));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        assertTrue(hasOpTypeImage2D(compiled.bytecode(), true));
    }

    @Test
    void generalAndTranslucentShadersInvokeShadeCoreExactlyOnceToPreventDoubleInlining()
            throws IOException {
        String blitGeneral =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/blit_general.slang"),
                        StandardCharsets.UTF_8);
        String translucent =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang"),
                        StandardCharsets.UTF_8);
        String bindlessBindings =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/bindless_bindings.slang"),
                        StandardCharsets.UTF_8);
        assertEquals(
                1,
                countOccurrences(blitGeneral, "shadeGeneralQuadPixelCore("),
                "blit_general.slang must invoke shadeGeneralQuadPixelCore exactly once");
        assertEquals(
                1,
                countOccurrences(translucent, "shadeGeneralQuadPixelCore("),
                "raster_translucent.slang must invoke shadeGeneralQuadPixelCore exactly once");
        assertTrue(
                bindlessBindings.contains("isTierBHandle(texHandleOrSlot)"),
                "BindlessAlbedoSampler must separate Tier B quadLocalUv from Tier A cropped texUv");
        assertTrue(
                blitGeneral.contains("BindlessAlbedoSampler<TieredBindlessMode>"),
                "blit_general.slang must use shared BindlessAlbedoSampler<TieredBindlessMode>");
        assertTrue(
                translucent.contains("BindlessAlbedoSampler<TieredBindlessMode>"),
                "raster_translucent.slang must use shared BindlessAlbedoSampler<TieredBindlessMode>");
    }

    @Test
    void skyAndCloudsAvoidsNanSpirvPowUbAndUnnecessaryTerrainWrites() throws IOException {
        String sky =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/sky_and_clouds.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(
                sky.contains("normalize(cross(orthoAxis, dir))"),
                "sampleCelestialBillboard must check cross length before normalizing");
        assertTrue(
                sky.contains("abs(dir.x) < 0.9"),
                "sampleCelestialBillboard must use two-axis orthogonal fallback");
        assertFalse(
                sky.contains("float3(1e-5, 0.0, 0.0)"),
                "evaluateOverworldSky must not add 1e-5 bias to rd.xz before normalize");
        assertTrue(
                sky.contains("azim > 1e-5 && elev > 1e-5"),
                "evaluateOverworldSky must guard Pow(0, y) UB");
        assertFalse(
                sky.contains("isSky ? float4(0.0, 0.0, 0.0, 0.0) : uOutColor[tid.xy]"),
                "Terrain pixels must defer uOutColor read/write until cloud.a > 0.001");

        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/sky_and_clouds",
                                "skyAndCloudsMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15(Map.of())));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
    }

    @Test
    void cutoutPassesResolveStaticTierBBindlessSlotViaMaterialsWithStaticBindlessEnabled()
            throws IOException {
        ShaderCompileOptions staticBindlessOn =
                ShaderCompileOptions.spirv15(
                        Map.of(
                                "ENABLE_STATIC_BINDLESS", "1",
                                "ENABLE_CUTOUT_ALPHA_MASK", "0"));
        ShaderCompileOptions staticBindlessDefault =
                ShaderCompileOptions.spirv15(Map.of("ENABLE_STATIC_BINDLESS", "1"));

        String[][] passes = {
            {"passes/quad_setup_general", "rasterMicroCutoutMain"},
            {"passes/raster_larrabee", "rasterLarrabeeCutoutMain"}
        };
        for (String[] pass : passes) {
            for (ShaderCompileOptions opts :
                    new ShaderCompileOptions[] {staticBindlessDefault, staticBindlessOn}) {
                CompiledArtifact compiled =
                        compiler.compile(
                                CompileRequest.classpath(
                                        pass[0], pass[1], ShaderStage.COMPUTE, opts));
                byte[] spirv = compiled.bytecode();
                SpirvTestAssertions.assertValidSpirv(spirv);
                SpirvTestAssertions.assertSpirvVersionAtLeast(spirv, 1, 5);
                ShaderReflection reflection = SpirvInspector.inspect(spirv);
                boolean hasMaterials =
                        reflection.bindings().stream()
                                .anyMatch(b ->
                                        b.set() == 0
                                                && b.binding() == 12
                                                && "uMaterials".equals(b.name()));
                boolean hasBindlessTextures =
                        reflection.bindings().stream()
                                .anyMatch(b ->
                                        b.set() == 2
                                                && b.binding() == 0
                                                && "g_Textures".equals(b.name()));
                assertTrue(
                        hasMaterials,
                        pass[0]
                                + " with ENABLE_STATIC_BINDLESS=1 must reference uMaterials (0:12) for Tier B cutout slot resolution");
                assertTrue(
                        hasBindlessTextures,
                        pass[0] + " with ENABLE_STATIC_BINDLESS=1 must reference g_Textures (2:0)");
            }
        }

        String quadSetupGeneral =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/quad_setup_general.slang"),
                        StandardCharsets.UTF_8);
        String bindlessBindings =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/bindless_bindings.slang"),
                        StandardCharsets.UTF_8);
        String rasterLarrabee =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/raster_larrabee.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                quadSetupGeneral.contains("StaticCutoutAlphaSampler(mat)")
                        && bindlessBindings.contains(
                                "kEnableStaticBindless != 0u || !isTierBHandle(mat.colorTexHandle)")
                        && bindlessBindings.contains("sampleTieredAlphaGrad("),
                "rasterMicroCutoutMain in quad_setup_general.slang must resolve static Tier A/B cutout handles via StaticCutoutAlphaSampler when kEnableStaticBindless != 0u");
        assertTrue(
                rasterLarrabee.contains(
                                "kEnableStaticBindless != 0u || !isTierBHandle(mat.colorTexHandle)")
                        && rasterLarrabee.contains("sampleTieredAlphaGrad("),
                "raster_larrabee.slang must resolve static Tier A/B cutout handles via uMaterials and sampleTieredAlphaGrad");
    }

    @Test
    void dynamicAnimFrameUsesUint2OffsetsForSubnormalSafety() throws IOException {
        String types =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                types.contains("public uint2 uvOffsetA;"),
                "DynamicAnimFrame.uvOffsetA must be uint2 to avoid IEEE-754 subnormal FTZ");
        assertTrue(
                types.contains("public uint2 uvOffsetB;"),
                "DynamicAnimFrame.uvOffsetB must be uint2 to avoid IEEE-754 subnormal FTZ");
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static boolean hasOpTypeImage2D(byte[] spirv, boolean arrayed) {
        ByteBuffer buf = ByteBuffer.wrap(spirv).order(ByteOrder.LITTLE_ENDIAN);
        int words = spirv.length / 4;
        int pos = 5;
        while (pos < words) {
            int first = buf.getInt(pos * 4);
            int opcode = first & 0xFFFF;
            int wordCount = first >>> 16;
            if (wordCount <= 0 || pos + wordCount > words) {
                break;
            }
            if (opcode == OP_TYPE_IMAGE && wordCount >= 6) {
                int dim = buf.getInt((pos + 3) * 4);
                int arr = buf.getInt((pos + 5) * 4);
                if (dim == DIM_2D && (arr != 0) == arrayed) {
                    return true;
                }
            }
            pos += wordCount;
        }
        return false;
    }
}
