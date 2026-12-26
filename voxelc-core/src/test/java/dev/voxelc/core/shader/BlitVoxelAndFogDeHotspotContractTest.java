package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.rendergraph.ProductionRenderGraphBuilder;
import dev.voxelc.core.rendergraph.RenderGraph;
import dev.voxelc.core.rendergraph.RenderPassSpec;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Contract & equivalence tests for Stage 1 Phase 4 Task 1:
 *
 * <ul>
 *   <li>3-FMA axis-aligned ray-plane solver in {@code blit_voxel.slang} ({@code
 *       uSkyCloud.invCamRelViewProj}, {@code |denom| >= 1e-6} grazing guard, {@code 1u << lod}
 *       scale, zero 3x3 homography inversion)
 *   <li>Always-uploaded {@code uSkyCloud} with zero-alloc matrix-inversion fallback and Sync2
 *       barrier
 *   <li>Bit-exact 32x32->64 {@code mulhi} + PoT shift variant hash in {@code material_eval.slang}
 *   <li>Hoisted {@code lightGridSlot * 1458u} + adaptive far 1-tap Light LOD in {@code
 *       blit_voxel.slang}
 *   <li>Squared-distance {@code sphSq <= minStart * minStart} fog early-out in {@code
 *       lighting_fog.slang}
 * </ul>
 */
@Tag("contract")
final class BlitVoxelAndFogDeHotspotContractTest {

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

    private static int vanillaWorldVoxelHash(int x, int y, int z) {
        long i = (long) (x * 3129871) ^ ((long) z * 116129781L) ^ (long) y;
        i = i * i * 42317861L + i * 11L;
        long seed = ((i >> 16) ^ 25214903917L) & 0xFFFFFFFFFFFFL;
        long nextSeed = (seed * 25214903917L + 11L) & 0xFFFFFFFFFFFFL;
        return (int) (nextSeed >>> 17);
    }

    private static int vanillaSelectVariantIndex(int offset, int count, int x, int y, int z) {
        if (count <= 1) {
            return offset;
        }
        long h = Integer.toUnsignedLong(vanillaWorldVoxelHash(x, y, z));
        if ((count & (count - 1)) == 0) {
            return offset + (int) ((Integer.toUnsignedLong(count) * h) >>> 31);
        }
        return offset + (int) Long.remainderUnsigned(h, Integer.toUnsignedLong(count));
    }

    /**
     * Exact Java mirror of the 32x32->64 umulExtended GPU algorithm in {@code material_eval.slang}.
     */
    private static int mulhi32WorldVoxelHash(int x, int y, int z) {
        int xTerm = x * 3129871;
        int aLo = xTerm;
        int aHi = xTerm >> 31;

        long zProd = Integer.toUnsignedLong(z) * Integer.toUnsignedLong(116129781);
        int bLo = (int) zProd;
        int bHi = (int) (zProd >>> 32) - (z < 0 ? 116129781 : 0);

        int cLo = y;
        int cHi = y >> 31;

        int iLo = aLo ^ bLo ^ cLo;
        int iHi = aHi ^ bHi ^ cHi;

        // m = i * 42317861 + 11 (mod 2^64)
        long mProd = Integer.toUnsignedLong(iLo) * Integer.toUnsignedLong(42317861);
        int mLo = (int) mProd;
        int mHi = (int) (mProd >>> 32) + iHi * 42317861;
        int mLoPlus = mLo + 11;
        if (Integer.compareUnsigned(mLoPlus, mLo) < 0) {
            mHi++;
        }
        mLo = mLoPlus;

        // r = i * m (mod 2^64)
        long rProd = Integer.toUnsignedLong(iLo) * Integer.toUnsignedLong(mLo);
        int rLo = (int) rProd;
        int rHi = (int) (rProd >>> 32) + iLo * mHi + iHi * mLo;

        int sLo = ((rLo >>> 16) | (rHi << 16)) ^ 0xDEECE66D;
        int sHi = ((rHi >>> 16) ^ 0x5) & 0xFFFF;

        long nProd = Integer.toUnsignedLong(sLo) * Integer.toUnsignedLong(0xDEECE66D);
        int nLo = (int) nProd;
        int nHi = (int) (nProd >>> 32) + sLo * 5 + sHi * 0xDEECE66D;
        int nLoPlus = nLo + 11;
        if (Integer.compareUnsigned(nLoPlus, nLo) < 0) {
            nHi++;
        }
        nLo = nLoPlus;
        nHi &= 0xFFFF;

        return (nLo >>> 17) | (nHi << 15);
    }

    private static int mulhi32SelectVariantIndex(int offset, int count, int x, int y, int z) {
        if (count <= 1) {
            return offset;
        }
        int h = mulhi32WorldVoxelHash(x, y, z);
        if ((count & (count - 1)) == 0) {
            int shift = 31 - Integer.numberOfTrailingZeros(count);
            return offset + (h >>> shift);
        }
        return offset + Integer.remainderUnsigned(h, count);
    }

    @Test
    void mulhi32WorldVoxelHashAndPotShiftMatchVanillaBitForBit() {
        int[] edgeCoords = {
            0,
            1,
            -1,
            15,
            -16,
            16,
            127,
            -128,
            32767,
            -32768,
            100_000,
            -100_000,
            30_000_000,
            -30_000_000,
            Integer.MAX_VALUE,
            Integer.MIN_VALUE
        };
        int[] counts = {1, 2, 3, 4, 5, 6, 7, 8, 12, 16, 17, 32, 64, 256, 1024};

        for (int x : edgeCoords) {
            for (int y : new int[] {-64, 0, 64, 319, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
                for (int z : edgeCoords) {
                    assertEquals(
                            vanillaWorldVoxelHash(x, y, z),
                            mulhi32WorldVoxelHash(x, y, z),
                            () -> "Hash mismatch at (" + x + "," + y + "," + z + ")");
                    for (int count : counts) {
                        assertEquals(
                                vanillaSelectVariantIndex(7, count, x, y, z),
                                mulhi32SelectVariantIndex(7, count, x, y, z),
                                () ->
                                        "Variant mismatch count="
                                                + count
                                                + " at ("
                                                + x
                                                + ","
                                                + y
                                                + ","
                                                + z
                                                + ")");
                    }
                }
            }
        }

        // Sweep 10,000 pseudo-random coordinates across Minecraft world bounds
        long rng = 0x9E3779B97F4A7C15L;
        for (int i = 0; i < 10_000; i++) {
            rng = rng * 6364136223846793005L + 1442695040888963407L;
            int x = (int) (rng >>> 32);
            rng = rng * 6364136223846793005L + 1442695040888963407L;
            int y = ((int) (rng >>> 48)) - 32768;
            rng = rng * 6364136223846793005L + 1442695040888963407L;
            int z = (int) (rng >>> 32);
            assertEquals(vanillaWorldVoxelHash(x, y, z), mulhi32WorldVoxelHash(x, y, z));
            int c = counts[i % counts.length];
            assertEquals(
                    vanillaSelectVariantIndex(3, c, x, y, z),
                    mulhi32SelectVariantIndex(3, c, x, y, z));
        }
    }

    @Test
    void blitVoxelUses3FmaAxisAlignedRayPlaneAdaptiveLightLodAndHoistedVariantHash()
            throws IOException {
        String src =
                Files.readString(
                        SHADERS_ROOT.resolve("passes/blit_voxel.slang"), StandardCharsets.UTF_8);

        assertFalse(
                src.contains("computeInvScreenHomography"),
                "blit_voxel.slang must replace 3x3 homography inversion with 3-FMA axis-aligned ray-plane solver");
        assertFalse(
                src.contains("solveScreenToPlaneUv"),
                "blit_voxel.slang must not call solveScreenToPlaneUv");
        assertTrue(
                src.contains("uSkyCloud.invCamRelViewProj"),
                "blit_voxel.slang must derive pixel rays from always-uploaded uSkyCloud.invCamRelViewProj");
        assertTrue(
                src.contains("abs(denom) >= 1e-6"),
                "blit_voxel.slang must guard grazing rays with abs(denom) >= 1e-6");
        assertTrue(
                src.contains("getSectionLod(meta)") && src.contains("1u << sectionLod"),
                "blit_voxel.slang must scale voxel quad coordinates by (1u << sectionLod) for LOD 0..7");
        assertTrue(
                src.contains("LIGHT_GRID_WORDS_PER_SECTION")
                        && src.contains("sampleLightGridAtBase("),
                "blit_voxel.slang must hoist lightGridSlot * LIGHT_GRID_WORDS_PER_SECTION once per quad");
        assertTrue(
                src.contains("useFarLightLod") && src.contains("4096.0"),
                "blit_voxel.slang must apply adaptive 1-tap far Light LOD for lod > 0 or dist >= 64m");
        assertTrue(
                src.contains("WaveActiveAllTrue(dot(camRelPos, camRelPos) >= 4096.0)"),
                "blit_voxel.slang must keep useFarLightLod wave-uniform so waveUniformVoxel cannot broadcast empty nU0/nU1 at 64m");

        int waveUniformIdx = src.indexOf("waveUniformVoxel");
        int selectVarIdx = src.indexOf("selectVariantIndex(");
        assertTrue(
                waveUniformIdx >= 0 && selectVarIdx > waveUniformIdx,
                "blit_voxel.slang must hoist waveUniformVoxel before selectVariantIndex(...)");
    }

    @Test
    void materialEvalUses32BitMulhiAndPotShiftWithZero64BitArithmeticInHash() throws IOException {
        String src =
                Files.readString(
                        SHADERS_ROOT.resolve("common/material_eval.slang"), StandardCharsets.UTF_8);
        int hashStart = src.indexOf("U32MulExtendedResult umul32x32Extended(");
        int animStart = src.indexOf("public void evalAnimFrameUvs(");
        assertTrue(
                hashStart >= 0 && animStart > hashStart,
                "Could not locate worldVoxelHash/selectVariantIndex block");
        String hashBlock = src.substring(hashStart, animStart);

        assertTrue(
                hashBlock.contains("OpUMulExtended") && hashBlock.contains("umul32x32Extended("),
                "worldVoxelHash must use 32x32->64 OpUMulExtended mulhi instructions");
        assertTrue(
                hashBlock.contains("firstbitlow("),
                "selectVariantIndex must replace 64-bit PoT multiply with shift by (31u - firstbitlow(variantCount))");
        assertFalse(
                hashBlock.contains("int64_t") || hashBlock.contains("uint64_t"),
                "worldVoxelHash and selectVariantIndex must contain zero 64-bit integer arithmetic");
    }

    @Test
    void lightingFogEarlyOutsOnSquaredDistanceBeforeSqrtOrLength() throws IOException {
        String src =
                Files.readString(
                        SHADERS_ROOT.resolve("common/lighting_fog.slang"), StandardCharsets.UTF_8);
        int fnStart = src.indexOf("public float3 applyVanillaFog(");
        int fnEnd = src.indexOf("public float3 applyDynamicOverlay(");
        assertTrue(fnStart >= 0 && fnEnd > fnStart, "Could not locate applyVanillaFog");
        String fogFn = src.substring(fnStart, fnEnd);

        int earlyOutIdx = fogFn.indexOf("sphSq <= minStart * minStart");
        int sqrtIdx = fogFn.indexOf("sqrt(sphSq)");
        int lengthIdx = fogFn.indexOf("length(");
        assertTrue(
                earlyOutIdx >= 0 && fogFn.contains("minStart > 0.0"),
                "applyVanillaFog must check minStart > 0.0 and sphSq <= minStart * minStart");
        assertTrue(
                sqrtIdx > earlyOutIdx && lengthIdx > earlyOutIdx,
                "Squared-distance fog early-out must execute before any sqrt/length SFU instruction");
    }

    @Test
    void sinkMatrixInversionFallbackProducesExactInverseAndRenderGraphTracksUSkyCloudRead()
            throws IOException {
        // Reversed-Z perspective with view rotation + small view-bobbing offset
        float[] m = {
            1.2f, 0.1f, -0.05f, -0.02f,
            -0.08f, -1.5f, 0.04f, 0.01f,
            0.03f, 0.07f, 0.0005f, -1.0f,
            0.04f, -0.06f, 0.05f, 0.0f
        };
        float[] inv = new float[16];
        assertTrue(SkyAndCloudUniformsLayout.invertColumnMajor4x4(m, inv));

        // Verify M * inv == I within 1e-5
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0.0f;
                for (int k = 0; k < 4; k++) {
                    sum += m[k * 4 + row] * inv[col * 4 + k];
                }
                float expected = (row == col) ? 1.0f : 0.0f;
                assertEquals(expected, sum, 1e-5f, "M * inv mismatch at (" + row + "," + col + ")");
            }
        }

        // Verify fallback ByteBuffer populates invCamRelViewProj at offset 0 when skyBytes == null
        ByteBuffer frameBytes =
                ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 16; i++) {
            frameBytes.putFloat(FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ + i * 4, m[i]);
        }
        frameBytes.position(0).limit(FrameUniformsLayout.BYTE_SIZE);

        ByteBuffer fallback =
                ByteBuffer.allocateDirect(SkyAndCloudUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        SkyAndCloudUniformsLayout.writeMinimalInvViewProj(
                frameBytes, fallback, new float[16], new float[16]);
        assertEquals(SkyAndCloudUniformsLayout.BYTE_SIZE, fallback.remaining());
        for (int i = 0; i < 16; i++) {
            assertEquals(
                    inv[i],
                    fallback.getFloat(
                            SkyAndCloudUniformsLayout.OFFSET_INV_CAM_REL_VIEW_PROJ + i * 4),
                    1e-6f);
        }

        // Verify VulkanRenderGraphCommandSink unconditionally uploads uSkyCloud on World frames
        String sinkSrc =
                Files.readString(
                        Path.of(
                                "src/main/java/dev/voxelc/core/vulkan/runtime/VulkanRenderGraphCommandSink.java"),
                        StandardCharsets.UTF_8);
        assertFalse(
                sinkSrc.contains(
                        "if (dispatchSkyClouds) {\n                runtime.writeBufferOrUpdate"),
                "VulkanRenderGraphCommandSink must always upload activeSkyCloudUniforms even when dispatchSkyClouds == false");
        assertTrue(
                sinkSrc.contains("writeMinimalInvViewProj"),
                "VulkanRenderGraphCommandSink must synthesize invCamRelViewProj when skyCloudUniformsBytes == null");

        // Verify RenderGraph declares U_SKY_CLOUD READ_UNIFORM on blit_voxel for Sync2 pre-transfer
        // visibility
        RenderGraph graph = ProductionRenderGraphBuilder.buildWorldGraph(1280, 720, false);
        RenderPassSpec blitVoxel =
                graph.compile().livePasses().stream()
                        .filter(p -> "blit_voxel".equals(p.id()))
                        .findFirst()
                        .orElseThrow();
        assertTrue(
                blitVoxel.usages().stream()
                        .anyMatch(u ->
                                EngineGraphResource.U_SKY_CLOUD
                                                .resourceName()
                                                .equals(u.resourceName())
                                        && u.accessMode() == ResourceAccessMode.READ_UNIFORM),
                "blit_voxel must declare U_SKY_CLOUD READ_UNIFORM so Sync2 guarantees upload visibility even when sky is off");
    }

    @Test
    void axisAligned3FmaRayPlaneMatchesHomographyAcrossAllSixFacesWithBobbing() {
        // Reversed-Z 70-deg FOV perspective * (view rotation + bobbing translation)
        float fy = (float) (1.0 / Math.tan(Math.toRadians(35.0)));
        float fx = fy / (16.0f / 9.0f);
        float near = 0.05f;
        float far = 256.0f;
        // View rotation (yaw=25deg, pitch=-15deg) + bobbing translation (0.08, -0.05, 0.03)
        float cy = (float) Math.cos(Math.toRadians(25.0)),
                sy = (float) Math.sin(Math.toRadians(25.0));
        float cp = (float) Math.cos(Math.toRadians(-15.0)),
                sp = (float) Math.sin(Math.toRadians(-15.0));
        float[] v = {
            cy, sy * sp, sy * cp, 0f, 0f, cp, -sp, 0f, -sy, cy * sp, cy * cp, 0f, 0.08f, -0.05f,
            0.03f, 1f
        };
        float[] p = {
            fx,
            0f,
            0f,
            0f,
            0f,
            -fy,
            0f,
            0f,
            0f,
            0f,
            near / (far - near),
            -1f,
            0f,
            0f,
            far * near / (far - near),
            0f
        };
        float[] vp = mul4x4(p, v);
        float[] invVp = new float[16];
        assertTrue(SkyAndCloudUniformsLayout.invertColumnMajor4x4(vp, invVp));

        float width = 1280f, height = 720f;
        float[][] normals = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
        float[][] tUs = {{0, 0, 1}, {0, 0, 1}, {1, 0, 0}, {1, 0, 0}, {1, 0, 0}, {1, 0, 0}};
        float[][] tVs = {{0, 1, 0}, {0, 1, 0}, {0, 0, 1}, {0, 0, 1}, {0, 1, 0}, {0, 1, 0}};
        float[][] origins = {
            {-6f, -2f, -14f}, {4f, -2f, -14f}, {-4f, -4f, -15f},
            {-4f, 4f, -15f}, {-3f, -2f, -16f}, {-3f, -2f, -12f}
        };

        for (int dir = 0; dir < 6; dir++) {
            float[] orig = origins[dir];
            float[] n = normals[dir];
            float[] tU = tUs[dir];
            float[] tV = tVs[dir];
            float sizeU = 5f, sizeV = 3f;
            float[] hitWorld = {
                orig[0] + tU[0] * 2.35f + tV[0] * 1.42f,
                orig[1] + tU[1] * 2.35f + tV[1] * 1.42f,
                orig[2] + tU[2] * 2.35f + tV[2] * 1.42f
            };
            float[] clip = mulMatVec4(vp, hitWorld[0], hitWorld[1], hitWorld[2], 1f);
            float ndcX = clip[0] / clip[3];
            float ndcY = clip[1] / clip[3];

            // 3-FMA axis-aligned ray-plane solver
            float invC2W = 1.0f / invVp[11];
            float roX = invVp[8] * invC2W, roY = invVp[9] * invC2W, roZ = invVp[10] * invC2W;
            float rxX = invVp[0] - roX * invVp[3],
                    rxY = invVp[1] - roY * invVp[3],
                    rxZ = invVp[2] - roZ * invVp[3];
            float ryX = invVp[4] - roX * invVp[7],
                    ryY = invVp[5] - roY * invVp[7],
                    ryZ = invVp[6] - roZ * invVp[7];
            float rbX = invVp[12] - roX * invVp[15],
                    rbY = invVp[13] - roY * invVp[15],
                    rbZ = invVp[14] - roZ * invVp[15];

            float rdX = rxX * ndcX + ryX * ndcY + rbX;
            float rdY = rxY * ndcX + ryY * ndcY + rbY;
            float rdZ = rxZ * ndcX + ryZ * ndcY + rbZ;
            float denom = rdX * n[0] + rdY * n[1] + rdZ * n[2];
            assertTrue(Math.abs(denom) >= 1e-6f);
            float planeDist =
                    (orig[0] - roX) * n[0] + (orig[1] - roY) * n[1] + (orig[2] - roZ) * n[2];
            float t = planeDist / denom;
            float px = roX + rdX * t, py = roY + rdY * t, pz = roZ + rdZ * t;
            float u = (px - orig[0]) * tU[0] + (py - orig[1]) * tU[1] + (pz - orig[2]) * tU[2];
            float vv = (px - orig[0]) * tV[0] + (py - orig[1]) * tV[1] + (pz - orig[2]) * tV[2];

            assertEquals(2.35f, u, 1e-4f, "u mismatch on dir=" + dir);
            assertEquals(1.42f, vv, 1e-4f, "v mismatch on dir=" + dir);

            // Check analytic screen-space derivative against finite difference (+1 pixel in X)
            float dNdcX = 2.0f / width;
            float drxX = rxX * dNdcX, drxY = rxY * dNdcX, drxZ = rxZ * dNdcX;
            float dDotN = (drxX * n[0] + drxY * n[1] + drxZ * n[2]) / denom;
            float dPdxX = (drxX - rdX * dDotN) * t;
            float dPdxY = (drxY - rdY * dDotN) * t;
            float dPdxZ = (drxZ - rdZ * dDotN) * t;
            float duDx = dPdxX * tU[0] + dPdxY * tU[1] + dPdxZ * tU[2];

            float ndcX2 = ndcX + dNdcX * 0.01f;
            float rd2X = rxX * ndcX2 + ryX * ndcY + rbX;
            float rd2Y = rxY * ndcX2 + ryY * ndcY + rbY;
            float rd2Z = rxZ * ndcX2 + ryZ * ndcY + rbZ;
            float t2 = planeDist / (rd2X * n[0] + rd2Y * n[1] + rd2Z * n[2]);
            float u2 =
                    (roX + rd2X * t2 - orig[0]) * tU[0]
                            + (roY + rd2Y * t2 - orig[1]) * tU[1]
                            + (roZ + rd2Z * t2 - orig[2]) * tU[2];
            assertEquals((u2 - u) / 0.01f, duDx, 1e-3f, "du/dx mismatch on dir=" + dir);
            assertTrue(sizeU > 0f && sizeV > 0f && height > 0f);
        }
    }

    private static float[] mul4x4(float[] a, float[] b) {
        float[] r = new float[16];
        for (int c = 0; c < 4; c++) {
            for (int row = 0; row < 4; row++) {
                float s = 0f;
                for (int k = 0; k < 4; k++) {
                    s += a[k * 4 + row] * b[c * 4 + k];
                }
                r[c * 4 + row] = s;
            }
        }
        return r;
    }

    private static float[] mulMatVec4(float[] m, float x, float y, float z, float w) {
        return new float[] {
            m[0] * x + m[4] * y + m[8] * z + m[12] * w,
            m[1] * x + m[5] * y + m[9] * z + m[13] * w,
            m[2] * x + m[6] * y + m[10] * z + m[14] * w,
            m[3] * x + m[7] * y + m[11] * z + m[15] * w
        };
    }

    @ParameterizedTest
    @EnumSource(
            value = BackendProfile.class,
            names = {"IMR_SSBO_MINMAX", "BASELINE_SSBO"})
    void blitVoxelCompilesToValidSpirv15AcrossProfiles(BackendProfile profile) {
        VirtualShaderOverlay overlay = BackendConfigGenerator.generateOverlay(profile);
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/blit_voxel",
                                "blitVoxelMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15(Map.of()).withOverlay(overlay)));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
        assertTrue(
                containsSpirvOpcode(compiled.bytecode(), 151),
                "Compiled blit_voxel SPIR-V must emit native OpUMulExtended (opcode 151) for 32x32->64 mulhi hash");
    }

    private static boolean containsSpirvOpcode(byte[] spirv, int targetOpcode) {
        ByteBuffer buf = ByteBuffer.wrap(spirv).order(ByteOrder.LITTLE_ENDIAN);
        int idx = 5; // skip 5-word SPIR-V header
        int wordCount = spirv.length / 4;
        while (idx < wordCount) {
            int header = buf.getInt(idx * 4);
            int op = header & 0xFFFF;
            int len = header >>> 16;
            if (len <= 0) {
                break;
            }
            if (op == targetOpcode) {
                return true;
            }
            idx += len;
        }
        return false;
    }
}
