package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.testutil.SpirvTestAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("contract")
class ShaderPackSdkContractTest {

    @Test
    void sampleExternalShaderPackCompilesAcrossBaselineAndImage64ProfilesUnmodified() {
        String samplePackShader = """
                import api.voxelc_api;

                [shader("compute")]
                [numthreads(8, 8, 1)]
                void packMain(uint3 tid : SV_DispatchThreadID)
                {
                    let frame = voxelcGetFrame();
                    if (tid.x >= frame.viewportAndTiles.x || tid.y >= frame.viewportAndTiles.y)
                    {
                        return;
                    }
                    let vis = voxelcReadVisBuffer(tid.xy);
                    let occluded = voxelcQueryHiZ(float2(tid.xy), float2(tid.xy) + float2(1.0, 1.0), 0.5);
                    let lightByte = voxelcSampleLightGrid(0u);
                    if (!isSkyVis(vis) && !occluded && lightByte < 256u)
                    {
                        g_CustomColortex[0][tid.xy] = float4(voxelcReadVisDepth(tid.xy), 0.0, 0.0, 1.0);
                    }
                }
                """;

        try (ShaderCompilerBackend backend = SharedTestShaderCompiler.backend()) {
            for (BackendProfile profile : new BackendProfile[] {
                    BackendProfile.BASELINE_SSBO,
                    BackendProfile.IMR_IMAGE64_MINMAX
            }) {
                ShaderCompileOptions opts = ShaderCompileOptions.spirv15(
                        Map.of(), BackendConfigGenerator.generateOverlay(profile));
                CompiledArtifact artifact = backend.compile(CompileRequest.inline(
                        "sample_external_pack", samplePackShader, "packMain", ShaderStage.COMPUTE, opts));
                SpirvTestAssertions.assertValidSpirv(artifact.bytecode());
                assertTrue(artifact.bytecode().length > 32);
            }
        }
    }
}
