package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.inspect.SpirvInspector;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.FramePassActivation;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

/**
 * Contract & mathematical verification tests for Stage 1 Phase 2 Task 1:
 *
 * <ul>
 *   <li>{@code HIZ_BUILD_PASS_A}: 8x4 subblock 256B coalesced {@code LDG.E.64} + {@code SHFL.XOR} +
 *       {@code 32 B} LDS (640x reduction from 20,480 B).
 *   <li>{@code HIZ_BUILD_PASS_B}: 1-WG 20 KiB LDS reading Mip 4 via {@code Sampler2D.Load} ({@code
 *       COMBINED_IMAGE_SAMPLER} / {@code TLD.LZ}) with {@code SHADER_SAMPLED_READ} Sync2 barrier.
 *   <li>Exact conservative min-depth parity across even and odd viewport dimensions.
 * </ul>
 */
@Tag("contract")
final class HiZPassSplitContractTest {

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
    void passAUses32ByteLdsCoalescedSubblockLoadAndPassBUsesSampledLoadTldLz() throws IOException {
        assertTrue(
                ComputePassId.HIZ_BUILD_PASS_A.requireSubgroupSize32(),
                "HIZ_BUILD_PASS_A should request Wave32 for 8x4 subblock SHFL.XOR reduction");

        ShaderCompileOptions minmaxOpts =
                ShaderCompileOptions.spirv15(
                        Map.of(),
                        BackendConfigGenerator.generateOverlay(
                                BackendProfile.IMR_SSBO_MINMAX, true, true));

        CompiledArtifact passA =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/hiz_build_pass_a",
                                "hiZBuildPassAMain",
                                ShaderStage.COMPUTE,
                                minmaxOpts));
        SpirvTestAssertions.assertValidSpirv(passA.bytecode());
        ShaderReflection reflA = SpirvInspector.inspect(passA.bytecode());
        assertEquals(List.of(256, 1, 1), reflA.workgroupSize());
        assertTrue(
                reflA.sharedMemoryBytes() <= 32,
                "HIZ_BUILD_PASS_A SPIR-V shared memory must be <= 32 B on Wave32, got "
                        + reflA.sharedMemoryBytes());

        String srcA =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/hiz_build_pass_a.slang"),
                        StandardCharsets.UTF_8);
        String backendIfaces =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/backend_interfaces.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(srcA.contains("WaveReadLaneAt("), "Pass A must use SHFL.XOR via WaveReadLaneAt");
        assertTrue(
                srcA.contains("readVisSubblockLane(uVisBuffer, tileId, sb, lane)"),
                "Pass A must load 8x4 subblock via readVisSubblockLane");
        assertTrue(
                backendIfaces.contains("buf[(tileId << 10u) | (sb << 5u) | lane]"),
                "VisBufferSsbo.readSubblockLaneRO must use 2-ALU ((tileId << 10u) | (sb << 5u) | lane)");

        CompiledArtifact passB =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/hiz_build_pass_b",
                                "hiZBuildPassBMain",
                                ShaderStage.COMPUTE,
                                minmaxOpts));
        SpirvTestAssertions.assertValidSpirv(passB.bytecode());
        ShaderReflection reflB = SpirvInspector.inspect(passB.bytecode());
        assertEquals(List.of(16, 16, 1), reflB.workgroupSize());
        assertEquals(
                20_480,
                reflB.sharedMemoryBytes(),
                "HIZ_BUILD_PASS_B should own the 20,480 B single-WG LDS scratch");

        Map<String, SpirvTestAssertions.SpirvDescriptorKind> kindsB =
                SpirvTestAssertions.extractDescriptorBindingKinds(passB.bytecode());
        assertEquals(
                SpirvTestAssertions.SpirvDescriptorKind.COMBINED_IMAGE_SAMPLER,
                kindsB.get("1:0"),
                "HIZ_BUILD_PASS_B uSrcMip (1:0) must be COMBINED_IMAGE_SAMPLER (Sampler2D.Load -> TLD.LZ)");

        // Verify RenderGraph emits SHADER_SAMPLED_READ_BIT | SHADER_STORAGE_WRITE_BIT barrier
        // between Pass A & Pass B
        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        ComputeOutputTarget target =
                ComputeOutputTarget.externalDirect(
                        1001L,
                        1002L,
                        1003L,
                        1004L,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        executor.executeWorld(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        32,
                        0,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, false, 0, false, false, false),
                        false,
                        target),
                sink);

        RecordingRenderGraphCommandSink.RecordedImageBarrier passBBarrier =
                sink.findImageBarrier("phase1_hiz_build_b", EngineGraphResource.HIZ_PYRAMID);
        assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, passBBarrier.oldLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, passBBarrier.newLayout());
        assertTrue(
                (passBBarrier.dstAccessMask() & VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT) != 0L,
                "phase1_hiz_build_b barrier must include VK_ACCESS_2_SHADER_SAMPLED_READ_BIT for uSrcMip TLD.LZ");
        assertTrue(
                (passBBarrier.dstAccessMask() & VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT) != 0L,
                "phase1_hiz_build_b barrier must include VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT for uDstMip0..6");
    }

    @Test
    void subblockWaveShufflePassAMatchesExactConservativeDepthAcrossOddAndEvenResolutions() {
        int[][] dims = {
            {16, 16},
            {17, 19},
            {33, 35},
            {47, 29},
            {64, 48},
            {129, 73}
        };
        Random rng = new Random(0x5A17_C0DEL);
        for (int[] wh : dims) {
            int w = wh[0];
            int h = wh[1];
            float[][] depth = new float[h][w];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    depth[y][x] = rng.nextFloat();
                }
            }
            // Plant sharp minima on extreme right/bottom odd border pixels
            depth[h - 1][w - 1] = 0.001f;
            depth[0][w - 1] = 0.002f;
            depth[h - 1][0] = 0.003f;

            int mips = Math.min(5, ViewportSizing.compute(w, h, 4096, 4096).hiZMipCount());
            float[][][] actual = simulatePassASubblockReduce(depth, w, h, mips);

            for (int k = 0; k < mips; k++) {
                int dstW = ViewportSizing.mipDim(w, k);
                int dstH = ViewportSizing.mipDim(h, k);
                for (int ty = 0; ty < dstH; ty++) {
                    for (int tx = 0; tx < dstW; tx++) {
                        // Conservative bound: mip[k][tx,ty] must be <= EVERY base pixel covered by
                        // (tx,ty)
                        int x0 = tx << k;
                        int x1 = (tx == dstW - 1) ? w : ((tx + 1) << k);
                        int y0 = ty << k;
                        int y1 = (ty == dstH - 1) ? h : ((ty + 1) << k);
                        float exactMin = 1.0f;
                        for (int y = y0; y < y1; y++) {
                            for (int x = x0; x < x1; x++) {
                                exactMin = Math.min(exactMin, depth[y][x]);
                            }
                        }
                        assertEquals(
                                exactMin,
                                actual[k][ty][tx],
                                0.0f,
                                "Conservative min mismatch at "
                                        + w
                                        + "x"
                                        + h
                                        + " mip="
                                        + k
                                        + " ("
                                        + tx
                                        + ","
                                        + ty
                                        + ")");
                    }
                }
            }
        }
    }

    /**
     * Exact CPU twin of {@code hiz_build_pass_a.slang} 8x4 subblock + SHFL.XOR + 32B LDS reduction.
     */
    private static float[][][] simulatePassASubblockReduce(
            float[][] depth, int w, int h, int dstMipCount) {
        float[][][] mips = new float[dstMipCount][][];
        for (int k = 0; k < dstMipCount; k++) {
            mips[k] = new float[ViewportSizing.mipDim(h, k)][ViewportSizing.mipDim(w, k)];
        }
        int numWgX = (w + 15) / 16;
        int numWgY = (h + 15) / 16;
        for (int wgy = 0; wgy < numWgY; wgy++) {
            for (int wgx = 0; wgx < numWgX; wgx++) {
                float[] sWarpMin = new float[8];
                for (int warpId = 0; warpId < 8; warpId++) {
                    float[] d0 = new float[32];
                    int[] gxArr = new int[32];
                    int[] gyArr = new int[32];
                    for (int lane = 0; lane < 32; lane++) {
                        int lx = ((warpId & 1) << 3) | (lane & 7);
                        int ly = ((warpId >> 1) << 2) | (lane >> 3);
                        int gx = (wgx << 4) | lx;
                        int gy = (wgy << 4) | ly;
                        gxArr[lane] = gx;
                        gyArr[lane] = gy;
                        boolean inBounds = gx < w && gy < h;
                        d0[lane] = inBounds ? depth[gy][gx] : 1.0f;
                        if (inBounds) {
                            mips[0][gy][gx] = d0[lane];
                        }
                    }

                    // Mip 1 via SHFL.XOR 1, 8
                    float[] d1 = new float[32];
                    int dstW1 = Math.max(1, w >> 1);
                    int dstH1 = Math.max(1, h >> 1);
                    for (int lane = 0; lane < 32; lane++) {
                        float v = Math.min(d0[lane], d0[lane ^ 1]);
                        d1[lane] = v;
                    }
                    float[] d1b = new float[32];
                    for (int lane = 0; lane < 32; lane++) {
                        float v = Math.min(d1[lane], d1[lane ^ 8]);
                        if ((lane & 9) == 0) {
                            int tx = gxArr[lane] >> 1;
                            int ty = gyArr[lane] >> 1;
                            if (tx < dstW1 && ty < dstH1) {
                                v = foldOddBorder(depth, w, h, 1, tx, ty, w, h, dstW1, dstH1, v);
                                if (dstMipCount > 1) {
                                    mips[1][ty][tx] = v;
                                }
                            } else {
                                v = 1.0f;
                            }
                        }
                        d1b[lane] = v;
                    }

                    // Mip 2 via SHFL.XOR 2, 16
                    float[] d2 = new float[32];
                    int prevW2 = dstW1;
                    int prevH2 = dstH1;
                    int dstW2 = Math.max(1, w >> 2);
                    int dstH2 = Math.max(1, h >> 2);
                    for (int lane = 0; lane < 32; lane++) {
                        d2[lane] = Math.min(d1b[lane], d1b[lane ^ 2]);
                    }
                    float[] d2b = new float[32];
                    for (int lane = 0; lane < 32; lane++) {
                        float v = Math.min(d2[lane], d2[lane ^ 16]);
                        if ((lane & 27) == 0) {
                            int tx = gxArr[lane] >> 2;
                            int ty = gyArr[lane] >> 2;
                            if (tx < dstW2 && ty < dstH2) {
                                v =
                                        foldOddBorder(
                                                depth, w, h, 2, tx, ty, prevW2, prevH2, dstW2,
                                                dstH2, v);
                                if (dstMipCount > 2) {
                                    mips[2][ty][tx] = v;
                                }
                            } else {
                                v = 1.0f;
                            }
                        }
                        d2b[lane] = v;
                    }

                    // 8x4 subblock min via SHFL.XOR 4 -> s_WarpMin[warpId]
                    sWarpMin[warpId] = Math.min(d2b[0], d2b[4]);
                }

                // Warp 0 reduces Mip 3 (2x2) and Mip 4 (1x1)
                int prevW3 = Math.max(1, w >> 2);
                int prevH3 = Math.max(1, h >> 2);
                int dstW3 = Math.max(1, w >> 3);
                int dstH3 = Math.max(1, h >> 3);
                float[] d3 = new float[4];
                for (int i = 0; i < 4; i++) {
                    int mx = i & 1;
                    int my = i >> 1;
                    int wTop = (my << 2) | mx;
                    int wBot = wTop | 2;
                    float v = Math.min(sWarpMin[wTop], sWarpMin[wBot]);
                    int tx = (wgx << 1) | mx;
                    int ty = (wgy << 1) | my;
                    if (tx < dstW3 && ty < dstH3) {
                        v = foldOddBorder(depth, w, h, 3, tx, ty, prevW3, prevH3, dstW3, dstH3, v);
                        if (dstMipCount > 3) {
                            mips[3][ty][tx] = v;
                        }
                    } else {
                        v = 1.0f;
                    }
                    d3[i] = v;
                }

                if (dstMipCount > 4) {
                    int dstW4 = Math.max(1, w >> 4);
                    int dstH4 = Math.max(1, h >> 4);
                    if (wgx < dstW4 && wgy < dstH4) {
                        float v = Math.min(Math.min(d3[0], d3[1]), Math.min(d3[2], d3[3]));
                        v = foldOddBorder(depth, w, h, 4, wgx, wgy, dstW3, dstH3, dstW4, dstH4, v);
                        mips[4][wgy][wgx] = v;
                    }
                }
            }
        }
        return mips;
    }

    private static float foldOddBorder(
            float[][] depth,
            int baseW,
            int baseH,
            int k,
            int tx,
            int ty,
            int prevW,
            int prevH,
            int dstW,
            int dstH,
            float md) {
        boolean oddX = (prevW & 1) != 0;
        boolean oddY = (prevH & 1) != 0;
        int xEnd = (tx == dstW - 1) ? baseW : Math.min((tx + 1) << k, baseW);
        int yEnd = (ty == dstH - 1) ? baseH : Math.min((ty + 1) << k, baseH);
        if (oddX && tx == dstW - 1) {
            int x0 = (prevW - 1) << (k - 1);
            int y0 = ty << k;
            for (int y = y0; y < yEnd; y++) {
                for (int x = x0; x < baseW; x++) {
                    md = Math.min(md, depth[y][x]);
                }
            }
        }
        if (oddY && ty == dstH - 1) {
            int x0 = tx << k;
            int y0 = (prevH - 1) << (k - 1);
            for (int y = y0; y < baseH; y++) {
                for (int x = x0; x < xEnd; x++) {
                    md = Math.min(md, depth[y][x]);
                }
            }
        }
        return md;
    }
}
