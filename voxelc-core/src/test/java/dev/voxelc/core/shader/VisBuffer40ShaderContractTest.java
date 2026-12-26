package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for Stage 1 Phase 1 Task 1: 40-bit {@code VisBuffer64} ({@code revZ24 + 22b/16b}),
 * {@code RasterQuad.edgeCornerBits[31:24]} depth-bias preservation, {@code
 * RWStructuredBuffer<uint2> uOccludedQuads}, and 0-atomic 32-bit SoA {@code raster_larrabee}.
 */
@Tag("contract")
final class VisBuffer40ShaderContractTest {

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
    void visBuffer40HelpersAndDepthBiasPreserveHighPayloadBitsInSpirv() {
        String probe =
                """
                import common.config;
                import common.v2_types;
                import common.visibility;
                import common.quad_clip_homography;
                import api.voxelc_api;

                [[vk::binding(0, 1)]] RWStructuredBuffer<uint2> uOccludedQuads;
                [[vk::binding(1, 1)]] Sampler2D<float> uHiZ;
                [[vk::binding(2, 1)]] RWStructuredBuffer<uint64_t> uOut;

                [shader("compute")]
                [numthreads(64, 1, 1)]
                void probeMain(uint3 tid : SV_DispatchThreadID)
                {
                    let payload = packStaticPayload40(PRIM_STREAM_STATIC_GENERAL, 4194303u, 65535u);
                    let revZ24 = quantizeRevZ24(0.5);
                    let packed = packVis64FromZ24(revZ24, payload.x, payload.y);
                    VisPayload sdkPayload = voxelcUnpackVisPayload(packed);

                    RasterQuad rq;
                    rq.invH_row0 = float3(1.0, 0.0, 0.0);
                    rq.primId = payload.x;
                    rq.invH_row1 = float3(0.0, 1.0, 0.0);
                    rq.rasterFlags = 0u;
                    rq.invH_row2 = float3(0.0, 0.0, 1.0);
                    rq.maxNdcZ = 0.5;
                    rq.depthPlane = float3(0.0, 0.0, 0.5);
                    rq.edgeCornerBits = (payload.y << 24u) | 0x155u;
                    applyDepthBiasTier(rq, 2u);

                    let culled = tryCullQuadByHiZ(
                        uint4(1u, 1u, 1280u, 720u),
                        uHiZ,
                        uOccludedQuads,
                        int4(0, 0, 10, 10),
                        0.25,
                        payload,
                        true,
                        true);

                    let preservedHi8 = unpackRasterPayloadHi8(rq);
                    let decodedSlot = unpackPayloadOwnerSlot(sdkPayload.lo32, preservedHi8);
                    uOut[tid.x] = packed ^ uint64_t(decodedSlot + (culled ? 1u : 0u));
                }
                """;
        CompiledArtifact artifact =
                compiler.compile(
                        CompileRequest.inline(
                                "vis40_contract_probe",
                                probe,
                                "probeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(artifact.bytecode());
    }

    @Test
    void shaderSourcesEnforceDepthBiasMaskUint2OccludedQuadsAndZeroAtomicSoaLarrabee()
            throws IOException {
        Path shadersRoot = Path.of("src/main/resources/assets/voxelc/shaders");
        String clipSrc =
                Files.readString(
                        shadersRoot.resolve("common/quad_clip_homography.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                clipSrc.contains("0xFFFFFCFFu"),
                "applyDepthBiasTier must mask with 0xFFFFFCFFu to preserve edgeCornerBits[31:24] payloadHi8");
        assertFalse(
                clipSrc.contains("rq.edgeCornerBits & 0xFFu"),
                "applyDepthBiasTier must not wipe edgeCornerBits[31:24]");

        String larrabeeSrc =
                Files.readString(
                        shadersRoot.resolve("passes/raster_larrabee.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                larrabeeSrc.contains("groupshared uint g_TileDepth[1024];")
                        && larrabeeSrc.contains("groupshared uint g_TilePrim[1024];"),
                "raster_larrabee must keep 0-atomic 32-bit SoA g_TileDepth/g_TilePrim");
        assertTrue(
                larrabeeSrc.contains("| 0xFFu"),
                "raster_larrabee classifyBatch must pack maxZBits with | 0xFFu conservative tie-break ceiling");
        assertTrue(
                larrabeeSrc.contains("revZ24 != 0u"),
                "raster_larrabee must guard against subnormal revZ24 == 0 sky alias");

        String clearSrc =
                Files.readString(shadersRoot.resolve("passes/clear.slang"), StandardCharsets.UTF_8);
        assertTrue(
                clearSrc.contains("RWStructuredBuffer<uint2> uOccludedQuads;"),
                "clear.slang must widen uOccludedQuads to RWStructuredBuffer<uint2>");

        String prefixSrc =
                Files.readString(
                        shadersRoot.resolve("passes/tile_prefix_sum.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                prefixSrc.contains("StructuredBuffer<uint2> uOccludedQuads;"),
                "tile_prefix_sum.slang must read uint2 uOccludedQuads");

        String setupSrc =
                Files.readString(
                        shadersRoot.resolve("passes/quad_setup.slang"), StandardCharsets.UTF_8);
        assertTrue(
                setupSrc.contains("RWStructuredBuffer<uint2> uOccludedQuads;"),
                "quad_setup.slang must widen uOccludedQuads to RWStructuredBuffer<uint2>");

        String setupGenSrc =
                Files.readString(
                        shadersRoot.resolve("passes/quad_setup_general.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                setupGenSrc.contains("RWStructuredBuffer<uint2> uOccludedQuads;"),
                "quad_setup_general.slang must widen uOccludedQuads to RWStructuredBuffer<uint2>");

        CompiledArtifact larrabee =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/raster_larrabee",
                                ComputePassId.RASTER_LARRABEE.entryPoint(),
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(larrabee.bytecode());
    }
}
