package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract test verifying Phase 1 FR-1 Slang helpers on {@code SectionMeta} V4 and {@code QuadData}
 * ({@code packedModifyStamps}, 24-bit {@code biomePaletteSlot}, {@code fadePhase8/fadeIn}, {@code
 * isQuadFloraSplat}, and {@code blit_voxel} / {@code quad_setup*} LOD scaling compilation).
 */
@Tag("contract")
final class SectionMetaV4ShaderContractTest {

    @Test
    void sectionMetaV4AndFloraSplatSlangHelpersCompileToValidSpirv() {
        String probe =
                """
                import common.v2_types;
                [[vk::binding(0, 0)]] StructuredBuffer<SectionMeta> uMetas;
                [[vk::binding(1, 0)]] StructuredBuffer<QuadData> uQuads;
                [[vk::binding(2, 0)]] RWStructuredBuffer<uint> uOut;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void probeMain(uint3 tid : SV_DispatchThreadID)
                {
                    let m = uMetas[0];
                    let q = uQuads[0];
                    uint acc = getSectionGeoModifyFrame16(m)
                             + getSectionLightModifyFrame16(m)
                             + getSectionBiomePaletteSlot(m)
                             + (isSectionContinuationSlice(m) ? 2u : 0u)
                             + (isQuadFloraSplat(q) ? 4u : 0u)
                             + unpackQuadMacroPorosityAo2(q)
                             + uint(unpackQuadMacroLightCoords(q).x * 15.0 + unpackQuadMacroLightCoords(q).y * 15.0);
                    uOut[0] = acc;
                }
                """;
        ShaderCompilerBackend compiler = SharedTestShaderCompiler.backend();
        CompiledArtifact artifact =
                compiler.compile(
                        CompileRequest.inline(
                                "section_meta_v4_probe",
                                probe,
                                "probeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        assertTrue(
                artifact.bytecode().length > 0,
                "Expected valid SPIR-V bytecode for SectionMeta V4 probe");
    }

    @Test
    void blitVoxelFloraSplatPreservesBiomeTintedTextureDetailWithoutUnconditionalBlendW1()
            throws Exception {
        String blitSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"));
        assertFalse(
                blitSrc.contains("select(matTintType != TINT_NONE, 1.0,"),
                "blit_voxel.slang must NOT force blendW = 1.0 for BIOME_TINTED grass/foliage");
        assertTrue(
                blitSrc.contains("unpackQuadMacroLightCoords(")
                        && blitSrc.contains("unpackQuadMacroPorosityAo2("),
                "blit_voxel.slang must evaluate per-face macro light and porosityAo2 for LOD >= 1");
        String debugBlitSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/debug_blit.slang"));
        assertTrue(
                debugBlitSrc.contains("unpackQuadMacroPorosityAo2("),
                "debug_blit.slang DEBUG_MODE_UV_AO must handle macro porosityAo2 cleanly for LOD >= 1");
        assertTrue(
                blitSrc.contains("!isMacro & isQuadCenterOccluded(q)"),
                "blit_voxel.slang must gate centerOccluded floor on !isMacro (sectionLod == 0u)");
    }
}
