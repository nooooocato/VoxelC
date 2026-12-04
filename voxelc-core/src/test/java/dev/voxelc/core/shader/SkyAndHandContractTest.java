package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.SpirvTestAssertions;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Contract tests for GPU Sky &amp; Clouds uniforms and First-Person Hand dynamic sub-range contracts.
 */
final class SkyAndHandContractTest {

    @Test
    void skyAndCloudUniformsRoundTrips320BytesInLittleEndian() {
        assertEquals(320, SkyAndCloudUniformsLayout.BYTE_SIZE);
        assertEquals(16, SkyAndCloudUniformsLayout.ALIGNMENT);

        float[] invVp = new float[] {
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, -1f, 0.5f,
                0f, 0f, 0f, 1f
        };
        SkyAndCloudUniformsLayout.SkyAndCloudUniforms src =
                new SkyAndCloudUniformsLayout.SkyAndCloudUniforms(
                        invVp,
                        0.48f, 0.66f, 1.0f, SkyAndCloudUniformsLayout.SKY_MODE_OVERWORLD,
                        0.9f, 0.35f, 0.1f, 0.7f,
                        0.0f, 0.866f, 0.5f, 0.25f,
                        0.0f, -0.866f, -0.5f, 3,
                        1.0f, 0.0f, 0.0f, 0.85f,
                        0.0f, 0.5f, 0.866f, 1.0f,
                        0.0f, -0.866f, 0.5f,
                        SkyAndCloudUniformsLayout.FLAG_DARK_DISC
                                | SkyAndCloudUniformsLayout.FLAG_CLOUDS_ENABLED
                                | SkyAndCloudUniformsLayout.FLAG_CLOUDS_FANCY,
                        0.95f, 0.97f, 1.0f, 0.8f,
                        192.0f, 70.0f, 14.25f, 118.75f,
                        256.0f, 256.0f, 384.0f, 0.4f,
                        0.2f, 0.9f, 0.3f, 0.785f,
                        0.0f, 0.0f, 0.25f, 0.25f,
                        0.25f, 0.0f, 0.5f, 0.25f,
                        0.5f, 0.0f, 0.75f, 0.25f,
                        12, 13, 14, 0
                );
        ByteBuffer buf = ByteBuffer.allocate(SkyAndCloudUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        SkyAndCloudUniformsLayout.writeTo(src, buf, 0);
        SkyAndCloudUniformsLayout.SkyAndCloudUniforms read = SkyAndCloudUniformsLayout.readFrom(buf, 0);
        assertArrayEquals(src.invCamRelViewProj(), read.invCamRelViewProj(), 1e-6f);
        assertEquals(src.skyMode(), read.skyMode());
        assertEquals(src.moonPhase(), read.moonPhase());
        assertEquals(src.flags(), read.flags());
        assertEquals(src.cloudsTexSlot(), read.cloudsTexSlot());
    }

    @Test
    void quadSetupDynamicAndEnvSkyCloudsCompileToSpirvWithMatchingStrides() {
        assertEquals(8, ComputePassId.QUAD_SETUP_DYNAMIC.descriptorPlan().pushConstantBytes());

        try (ShaderCompilerBackend compiler = new RefuxSlangBackend()) {
            CompiledArtifact dynArt = compiler.compile(CompileRequest.classpath(
                    "passes/quad_setup_dynamic", "quadSetupDynamicMain",
                    ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
            SpirvTestAssertions.assertValidSpirv(dynArt.bytecode());

            CompiledArtifact skyArt = compiler.compile(CompileRequest.classpath(
                    "passes/sky_and_clouds", "skyAndCloudsMain",
                    ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
            SpirvTestAssertions.assertValidSpirv(skyArt.bytecode());
            SpirvTestAssertions.assertSpirvVersionAtLeast(skyArt.bytecode(), 1, 5);
            SpirvTestAssertions.assertStructArrayStride(skyArt.bytecode(), "SkyAndCloudUniforms", 320);
        }
    }

    @Test
    void dynamicQuadRingSupportsSubRangeUploadForFirstPersonHand() {
        int[] lastUpload = new int[2];
        ByteBuffer[] mapped = new ByteBuffer[DynamicQuadRingBuffer.FRAMES_IN_FLIGHT];
        for (int i = 0; i < mapped.length; i++) {
            mapped[i] = ByteBuffer.allocate(16 * GeneralQuadLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        }
        DynamicQuadRingBuffer ring = new DynamicQuadRingBuffer(new DynamicQuadRingBuffer.DynamicQuadRingBackend() {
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
            public void uploadSlotRange(int ringSlot, ByteBuffer src, int byteOffset, int byteLength) {
                lastUpload[0] = byteOffset;
                lastUpload[1] = byteLength;
            }
        }, 16);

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
}
