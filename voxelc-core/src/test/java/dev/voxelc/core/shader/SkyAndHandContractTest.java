package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for GPU Sky &amp; Clouds uniforms and First-Person Hand dynamic sub-range
 * contracts.
 */
@Tag("contract")
final class SkyAndHandContractTest {

    @Test
    void skyAndCloudUniformsRoundTrips320BytesInLittleEndian() {
        assertEquals(320, SkyAndCloudUniformsLayout.BYTE_SIZE);
        assertEquals(16, SkyAndCloudUniformsLayout.ALIGNMENT);

        float[] invVp =
                new float[] {
                    1f, 0f, 0f, 0f,
                    0f, 1f, 0f, 0f,
                    0f, 0f, -1f, 0.5f,
                    0f, 0f, 0f, 1f
                };
        SkyAndCloudUniformsLayout.SkyAndCloudUniforms src =
                SkyAndCloudUniformsLayout.builder()
                        .invCamRelViewProj(invVp)
                        .atmosphere(
                                new SkyAndCloudUniformsLayout.SkyAtmosphere(
                                        0.48f,
                                        0.66f,
                                        1.0f,
                                        SkyAndCloudUniformsLayout.SKY_MODE_OVERWORLD,
                                        0.9f,
                                        0.35f,
                                        0.1f,
                                        0.7f,
                                        1.0f,
                                        SkyAndCloudUniformsLayout.FLAG_DARK_DISC
                                                | SkyAndCloudUniformsLayout.FLAG_CLOUDS_ENABLED
                                                | SkyAndCloudUniformsLayout.FLAG_CLOUDS_FANCY))
                        .lighting(
                                new SkyAndCloudUniformsLayout.CelestialLighting(
                                        0.0f, 0.866f, 0.5f, 0.25f, 0.0f, -0.866f, -0.5f, 3, 0.785f,
                                        0.4f, 0.2f, 0.9f, 0.3f))
                        .stars(
                                new SkyAndCloudUniformsLayout.StarBasis(
                                        1.0f, 0.0f, 0.0f, 0.85f, 0.0f, 0.5f, 0.866f, 0.0f, -0.866f,
                                        0.5f))
                        .clouds(
                                new SkyAndCloudUniformsLayout.CloudConfig(
                                        0.95f,
                                        0.97f,
                                        1.0f,
                                        0.8f,
                                        192.0f,
                                        70.0f,
                                        14.25f,
                                        118.75f,
                                        256.0f,
                                        256.0f,
                                        384.0f,
                                        SkyAndCloudUniformsLayout.DEFAULT_CLOUD_CELL_SIZE,
                                        SkyAndCloudUniformsLayout.DEFAULT_CLOUD_THICKNESS))
                        .sprites(
                                new SkyAndCloudUniformsLayout.CelestialSprites(
                                        0.0f,
                                        0.0f,
                                        0.25f,
                                        0.25f,
                                        0.25f,
                                        0.0f,
                                        0.5f,
                                        0.25f,
                                        0.5f,
                                        0.0f,
                                        0.75f,
                                        0.25f,
                                        12,
                                        13,
                                        14,
                                        0,
                                        SkyAndCloudUniformsLayout.DEFAULT_SUN_HALF_EXTENT,
                                        SkyAndCloudUniformsLayout.DEFAULT_MOON_HALF_EXTENT))
                        .build();
        ByteBuffer buf =
                ByteBuffer.allocate(SkyAndCloudUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        SkyAndCloudUniformsLayout.writeTo(src, buf, 0);
        SkyAndCloudUniformsLayout.SkyAndCloudUniforms read =
                SkyAndCloudUniformsLayout.readFrom(buf, 0);
        assertArrayEquals(src.invCamRelViewProj(), read.invCamRelViewProj(), 1e-6f);
        assertEquals(src.atmosphere().skyMode(), read.atmosphere().skyMode());
        assertEquals(src.lighting().moonPhase(), read.lighting().moonPhase());
        assertEquals(src.atmosphere().flags(), read.atmosphere().flags());
        assertEquals(src.sprites().cloudsTexSlot(), read.sprites().cloudsTexSlot());
    }

    @Test
    void quadSetupDynamicAndEnvSkyCloudsCompileToSpirvWithMatchingStrides() {
        assertEquals(8, ComputePassId.QUAD_SETUP_DYNAMIC.descriptorPlan().pushConstantBytes());

        try (ShaderCompilerBackend compiler = SharedTestShaderCompiler.backend()) {
            CompiledArtifact dynArt =
                    compiler.compile(
                            CompileRequest.classpath(
                                    "passes/quad_setup_dynamic",
                                    "quadSetupDynamicMain",
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15()));
            SpirvTestAssertions.assertValidSpirv(dynArt.bytecode());

            CompiledArtifact skyArt =
                    compiler.compile(
                            CompileRequest.classpath(
                                    "passes/sky_and_clouds",
                                    "skyAndCloudsMain",
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15()));
            SpirvTestAssertions.assertValidSpirv(skyArt.bytecode());
            SpirvTestAssertions.assertSpirvVersionAtLeast(skyArt.bytecode(), 1, 5);
            SpirvTestAssertions.assertUniformBlockSize(
                    skyArt.bytecode(), "SkyAndCloudUniforms", 320);
        }
    }

    @Test
    void dynamicQuadRingSupportsSubRangeUploadForFirstPersonHand() {
        int[] lastUpload = new int[2];
        ByteBuffer[] mapped = new ByteBuffer[DynamicQuadRingBuffer.FRAMES_IN_FLIGHT];
        for (int i = 0; i < mapped.length; i++) {
            mapped[i] =
                    ByteBuffer.allocate(16 * GeneralQuadLayout.BYTE_SIZE)
                            .order(ByteOrder.LITTLE_ENDIAN);
        }
        DynamicQuadRingBuffer ring =
                new DynamicQuadRingBuffer(
                        new DynamicQuadRingBuffer.DynamicQuadRingBackend() {
                            @Override
                            public ByteBuffer mapSlot(int ringSlot, int capacityBytes) {
                                return mapped[ringSlot];
                            }

                            @Override
                            public void uploadSlot(int ringSlot, ByteBuffer src, int byteLength) {
                                lastUpload[0] = 0;
                                lastUpload[1] = byteLength;
                            }

                            @Override
                            public void uploadSlotRange(
                                    int ringSlot, ByteBuffer src, int byteOffset, int byteLength) {
                                lastUpload[0] = byteOffset;
                                lastUpload[1] = byteLength;
                            }
                        },
                        16);

        ring.beginFrame(5L);
        ring.appendQuadRaw(0, 0, 0, 0, 1, 0, 0, -1, 0, 1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 0);
        ring.appendQuadRaw(1, 0, 0, 0, 1, 0, 0, -1, 0, 1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 0);
        assertEquals(2 * GeneralQuadLayout.BYTE_SIZE, ring.flushAndUpload());
        int handOffset = ring.quadCount();
        assertEquals(2, handOffset);

        ring.appendQuadRaw(2, 0, 0, 0, 1, 0, 0, -1, 0, 1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 0);
        int uploadedHandBytes = ring.flushSubRangeAndUpload(handOffset);
        assertEquals(GeneralQuadLayout.BYTE_SIZE, uploadedHandBytes);
        assertEquals(2 * GeneralQuadLayout.BYTE_SIZE, lastUpload[0]);
        assertEquals(GeneralQuadLayout.BYTE_SIZE, lastUpload[1]);
    }

    @Test
    void skyAndCloudsUsesSingleMatrixMulRayReconstructionExitFaceShadingAndBoundedDda()
            throws IOException {
        String skySrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/sky_and_clouds.slang"),
                        StandardCharsets.UTF_8);

        int rayStart = skySrc.indexOf("float3 reconstructViewRay(");
        int rayEnd = skySrc.indexOf("uint hashUint3(", rayStart);
        String rayFn = skySrc.substring(rayStart, rayEnd);
        int mulCount = rayFn.split("mul\\(invCamRelViewProj").length - 1;
        assertEquals(
                1,
                mulCount,
                "reconstructViewRay must perform invCamRelViewProj matrix multiply only once via base + colZ * z");
        assertTrue(
                rayFn.contains("colZ"),
                "reconstructViewRay must offset base by Z column vector colZ");
        assertTrue(
                skySrc.contains("max(abs(h.w), kInvProjMinAbsW)"),
                "reconstructViewRay must preserve perspective divide NaN guard");

        assertTrue(
                skySrc.contains("starUpAndHorizon.w"),
                "evaluateOverworldSky must apply starUpAndHorizon.w (horizonBias)");
        assertTrue(
                skySrc.contains("sky.texSlots.w")
                        && skySrc.contains("opaqueCloserThanClouds")
                        && skySrc.contains("WaveActiveAnyTrue(needsPixelWork)"),
                "skyAndCloudsMain must use sky.texSlots.w for conservative cloud early-out and lazy uOutColor write guards");

        assertTrue(
                skySrc.contains("kCloudMaxDdaSteps = 128"),
                "marchCloudLayer must define kCloudMaxDdaSteps = 128");
        assertFalse(
                skySrc.contains("stepIdx < 48"),
                "marchCloudLayer must not cap 3D DDA at hardcoded 48 steps");
        assertTrue(
                skySrc.contains("kCloudShadeTop")
                        && skySrc.contains("kCloudShadeBottom")
                        && skySrc.contains("kCloudShadeSideX")
                        && skySrc.contains("kCloudShadeSideZ"),
                "marchCloudLayer must use named cloud exit-face directional shade constants");
        assertTrue(
                skySrc.contains("tY <="),
                "marchCloudLayer interior branch must compare vertical vs horizontal exit distance for face shading");
        assertTrue(
                skySrc.contains("saturate(sky.sunDirAndRain.w)"),
                "evaluateOverworldSky must use SkyRenderState.rainBrightness (1.0 - rainLevel) directly");
        assertFalse(
                skySrc.contains("1.0 - sky.sunDirAndRain.w"),
                "evaluateOverworldSky must not double-invert rainBrightness (hides sun/moon on clear days)");
    }
}
