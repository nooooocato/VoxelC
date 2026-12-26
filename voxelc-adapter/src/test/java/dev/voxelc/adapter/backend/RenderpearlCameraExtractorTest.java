package dev.voxelc.adapter.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.layout.FrameFlagBit;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.testutil.AllocationAssertions;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests byte-for-byte parity and zero-allocation steady-state direct {@link ByteBuffer}
 * serialization in {@link RenderpearlCameraExtractor}.
 */
class RenderpearlCameraExtractorTest {

    @Test
    void directWorldAndHandWritersMatchFrameUniformsBuilderByteForByte() {
        Matrix4f proj =
                new Matrix4f()
                        .perspective(
                                (float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 256.0f, true);
        Matrix4f hudProj =
                new Matrix4f()
                        .perspective(
                                (float) Math.toRadians(65.0), 16.0f / 9.0f, 0.05f, 128.0f, true);
        Matrix4f viewRot =
                new Matrix4f()
                        .rotateX((float) Math.toRadians(-12.0))
                        .rotateY((float) Math.toRadians(35.0));
        Matrix4f revWorld = RenderpearlCameraExtractor.ensureReversedZProjection(proj).mul(viewRot);

        RenderpearlCameraExtractor.CapturedCameraFrame frame =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        revWorld, -42.375, 71.125, 19.875, 1920, 1080, 0.4f, 0.5f, 0.6f, 1.0f,
                        16.0f, 192.0f, 128.0f, 224.0f, 256.0f, 384.0f, 256.0f, 0.0f, 0.0f, -1.0f,
                        viewRot, 1.25f, true);

        ConfigTable config = ConfigTable.defaults();
        int flags = FrameUniformsLayout.packFrameFlags(512);

        ByteBuffer expectedWorld =
                ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer actualWorld =
                ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        FrameUniformsLayout.FrameUniforms builtWorld =
                RenderpearlCameraExtractor.buildFrameUniforms(
                        frame, config, 123, 5, flags, 9.75f, 8192.0f, 1, 24, 12);
        FrameUniformsLayout.writeTo(builtWorld, expectedWorld, 0);
        RenderpearlCameraExtractor.writeWorldFrameUniforms(
                frame, config, 123, 5, flags, 9.75f, 8192.0f, 1, 24, 12, actualWorld, 0);

        for (int i = 0; i < FrameUniformsLayout.BYTE_SIZE; i++) {
            assertEquals(
                    expectedWorld.get(i), actualWorld.get(i), "World byte mismatch at offset " + i);
        }

        // Hand with explicit HUD projection
        ByteBuffer expectedHand =
                ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer actualHand =
                ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        FrameUniformsLayout.FrameUniforms builtHand =
                RenderpearlCameraExtractor.buildHandFrameUniforms(
                        frame, hudProj, config, 5, flags, 9.75f, 8192.0f, 24, 12);
        FrameUniformsLayout.writeTo(builtHand, expectedHand, 0);

        Matrix4f scratchProj = new Matrix4f();
        Matrix4f scratchCombined = new Matrix4f();
        RenderpearlCameraExtractor.writeHandFrameUniforms(
                frame,
                hudProj,
                config,
                5,
                flags,
                9.75f,
                8192.0f,
                24,
                12,
                scratchProj,
                scratchCombined,
                actualHand,
                0);

        for (int i = 0; i < FrameUniformsLayout.BYTE_SIZE; i++) {
            assertEquals(
                    expectedHand.get(i), actualHand.get(i), "Hand byte mismatch at offset " + i);
        }

        // Hand with null HUD projection fallback
        ByteBuffer expectedHandNull =
                ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer actualHandNull =
                ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        FrameUniformsLayout.writeTo(
                RenderpearlCameraExtractor.buildHandFrameUniforms(
                        frame,
                        null,
                        config,
                        0,
                        FrameFlagBit.CLOUD_LAYER_ACTIVE.mask(),
                        1.5f,
                        4096.0f,
                        16,
                        8),
                expectedHandNull,
                0);
        RenderpearlCameraExtractor.writeHandFrameUniforms(
                frame,
                null,
                config,
                0,
                FrameFlagBit.CLOUD_LAYER_ACTIVE.mask(),
                1.5f,
                4096.0f,
                16,
                8,
                scratchProj,
                scratchCombined,
                actualHandNull,
                0);
        for (int i = 0; i < FrameUniformsLayout.BYTE_SIZE; i++) {
            assertEquals(
                    expectedHandNull.get(i),
                    actualHandNull.get(i),
                    "Hand (null proj) byte mismatch at offset " + i);
        }

        // Reject BIG_ENDIAN buffer upfront without mutating any matrix bytes
        ByteBuffer bigEndianDst =
                ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.BIG_ENDIAN);
        bigEndianDst.putInt(0, 0x12345678);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        RenderpearlCameraExtractor.writeWorldFrameUniforms(
                                frame,
                                config,
                                123,
                                5,
                                flags,
                                9.75f,
                                8192.0f,
                                1,
                                24,
                                12,
                                bigEndianDst,
                                0));
        assertEquals(
                0x12345678,
                bigEndianDst.getInt(0),
                "Failed endianness check must not partially overwrite destination buffer");
    }

    @Test
    void
            clipmapVanillaFogSuppressionDisablesClearOverworldFogWhilePreservingUnderwaterAndNetherFog() {
        Matrix4f id = new Matrix4f();
        // 1. Clear Overworld air (envEnd=256, renderEnd=256): both pushed out to
        // LOD_SUPPRESSED_FOG_DISTANCE.
        var overworld =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        id, 0, 64, 0, 1280, 720, 0.7f, 0.8f, 1.0f, 1.0f, 192.0f, 256.0f, 224.0f,
                        256.0f, 256.0f, 384.0f, 256.0f, 0, 0, -1, id, 1.0f, false);
        var suppressed = RenderpearlCameraExtractor.buildShadingUniforms(overworld, true);
        assertEquals(
                RenderpearlCameraExtractor.LOD_SUPPRESSED_FOG_DISTANCE, suppressed.fogRenderEnd());
        assertEquals(
                RenderpearlCameraExtractor.LOD_SUPPRESSED_FOG_DISTANCE, suppressed.fogEnvEnd());

        // 2. Underwater / blindness (envEnd=24 < 128): environmental fog preserved, render wall
        // suppressed.
        var underwater =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        id, 0, 50, 0, 1280, 720, 0.1f, 0.2f, 0.5f, 1.0f, 0.0f, 24.0f, 224.0f,
                        256.0f, 256.0f, 384.0f, 256.0f, 0, 0, -1, id, 1.0f, false);
        var underwaterOut = RenderpearlCameraExtractor.buildShadingUniforms(underwater, true);
        assertEquals(
                24.0f, underwaterOut.fogEnvEnd(), "Underwater environmental fog must be preserved");
        assertEquals(
                RenderpearlCameraExtractor.LOD_SUPPRESSED_FOG_DISTANCE,
                underwaterOut.fogRenderEnd());

        // 3. Nether (netherEntityLight=true): atmospheric environmental fog preserved, render wall
        // suppressed.
        var nether =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        id, 0, 64, 0, 1280, 720, 0.2f, 0.05f, 0.05f, 1.0f, 32.0f, 192.0f, 224.0f,
                        256.0f, 256.0f, 384.0f, 256.0f, 0, 0, -1, id, 1.0f, true);
        var netherOut = RenderpearlCameraExtractor.buildShadingUniforms(nether, true);
        assertEquals(
                192.0f,
                netherOut.fogEnvEnd(),
                "Nether atmospheric environmental fog must be preserved");
        assertEquals(
                RenderpearlCameraExtractor.LOD_SUPPRESSED_FOG_DISTANCE, netherOut.fogRenderEnd());
    }

    @Test
    @Tag("integration")
    void directWorldAndHandUniformWritersAllocateZeroHeapBytesInSteadyState() {
        Matrix4f proj =
                new Matrix4f()
                        .perspective(
                                (float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 256.0f, true);
        Matrix4f hudProj =
                new Matrix4f()
                        .perspective(
                                (float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 256.0f, true);
        Matrix4f viewRot = new Matrix4f().rotateY((float) Math.toRadians(20.0));
        Matrix4f revWorld = RenderpearlCameraExtractor.ensureReversedZProjection(proj).mul(viewRot);
        RenderpearlCameraExtractor.CapturedCameraFrame frame =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        revWorld, 10.25, 64.5, -3.75, 1920, 1080, 0.5f, 0.6f, 0.7f, 1.0f, 16.0f,
                        192.0f, 128.0f, 224.0f, 256.0f, 384.0f, 256.0f, 0.0f, 0.0f, -1.0f, viewRot,
                        1.0f, false);
        ConfigTable config = ConfigTable.defaults();
        int flags = FrameUniformsLayout.packFrameFlags(256);
        ByteBuffer worldDst =
                ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer handDst =
                ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        Matrix4f scratchProj = new Matrix4f();
        Matrix4f scratchCombined = new Matrix4f();

        AllocationAssertions.assertZeroAllocations(
                2_000,
                100,
                () -> {
                    RenderpearlCameraExtractor.writeWorldFrameUniforms(
                            frame, config, 64, 5, flags, 12.0f, 4096.0f, 1, 16, 8, worldDst, 0);
                    RenderpearlCameraExtractor.writeHandFrameUniforms(
                            frame,
                            hudProj,
                            config,
                            5,
                            flags,
                            12.0f,
                            4096.0f,
                            16,
                            8,
                            scratchProj,
                            scratchCombined,
                            handDst,
                            0);
                },
                "RenderpearlCameraExtractor.writeWorldAndHandFrameUniforms");
    }

    @Test
    void extendReversedZFarPlaneInPlaceExtendsMc26ReversedZAndForwardZWithoutDistortingNearOrFov() {
        // Exact MC 26.3 Projection.getMatrix Reversed-Z call: setPerspective(fov, aspect, zFar,
        // zNear, true)
        float fov = (float) Math.toRadians(70.0);
        Matrix4f revZ = new Matrix4f().setPerspective(fov, 16.0f / 9.0f, 1024.0f, 0.05f, true);
        float origM00 = revZ.m00();
        float origM11 = revZ.m11();
        assertTrue(RenderpearlCameraExtractor.isReversedZProjection(revZ));

        RenderpearlCameraExtractor.extendReversedZFarPlaneInPlace(revZ, 4096.0f);
        assertTrue(RenderpearlCameraExtractor.isReversedZProjection(revZ));
        assertEquals(origM00, revZ.m00(), 1e-6f);
        assertEquals(origM11, revZ.m11(), 1e-6f);

        Vector4f nearPt = new Vector4f(0.0f, 0.0f, -0.05f, 1.0f).mul(revZ);
        Vector4f oldFarPt = new Vector4f(0.0f, 0.0f, -1024.0f, 1.0f).mul(revZ);
        Vector4f newFarPt = new Vector4f(0.0f, 0.0f, -4096.0f, 1.0f).mul(revZ);
        assertEquals(
                1.0f,
                nearPt.z / nearPt.w,
                1e-5f,
                "Reversed-Z near plane (0.05m) must still map to NDC z = 1.0");
        assertTrue(
                (oldFarPt.z / oldFarPt.w) > 0.0f,
                "2048m/1024m horizon beyond Vanilla RD=16 must no longer clip");
        assertEquals(
                0.0f,
                newFarPt.z / newFarPt.w,
                1e-5f,
                "Extended 4096m far plane must map to NDC z = 0.0");

        // Orthographic matrices must remain 100% untouched.
        Matrix4f ortho = new Matrix4f().setOrtho(-10f, 10f, -10f, 10f, 0.05f, 256.0f, true);
        Matrix4f orthoCopy = new Matrix4f(ortho);
        RenderpearlCameraExtractor.extendReversedZFarPlaneInPlace(ortho, 4096.0f);
        assertEquals(orthoCopy, ortho);
    }

    @Test
    void worldFrameUniformsHonorHorizonMaxDistanceAndSolidifyFarMeters() {
        Matrix4f id = new Matrix4f();
        var frame =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        id, 0.0, 64.0, 0.0, 1920, 1080, 0.5f, 0.6f, 0.7f, 1.0f, 16.0f, 192.0f,
                        128.0f, 224.0f, 256.0f, 384.0f, 256.0f, 0.0f, 0.0f, -1.0f, id, 1.0f, false);
        ConfigTable config = ConfigTable.defaults();
        config.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 128, ConfigKey.LAYER_SOLVER);
        config.setInt(ConfigKey.HORIZON_MAX_DISTANCE, 1024, ConfigKey.LAYER_SESSION);

        ByteBuffer dst =
                ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        RenderpearlCameraExtractor.writeWorldFrameUniforms(
                frame, id, config, 16, 5, 0, 1.0f, 4096.0f, 0, 16, 8, 12, 132, dst, 0);
        FrameUniformsLayout.FrameUniforms decoded = FrameUniformsLayout.readFrom(dst, 0);
        assertEquals(
                1024.0f * 16.0f,
                decoded.maxFrustumDistBlocks(),
                1e-3f,
                "GPU maxDistBlocks must honor HORIZON_MAX_DISTANCE even when MAX_FRUSTUM_DISTANCE stays at 128c");
        assertEquals(
                132,
                (decoded.cutoutLodParams() >>> 16) & 0xFF,
                "tuningParams.w[23:16] must carry configured solidifyFarMeters to GPU");
        assertFalse(
                FrameUniformsLayout.isCameraSubmerged(decoded.flags()),
                "Clear-air camera must not set FRAME_FLAG_CAMERA_SUBMERGED");

        var submergedFrame =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        id, 0.0, 54.0, 0.0, 1920, 1080, 0.08f, 0.43f, 1.0f, 1.0f, -8.0f, 96.0f,
                        128.0f, 224.0f, 256.0f, 384.0f, 256.0f, 0.0f, 0.0f, -1.0f, id, 1.0f, false,
                        true);
        RenderpearlCameraExtractor.writeWorldFrameUniforms(
                submergedFrame, id, config, 16, 5, 0, 1.0f, 4096.0f, 0, 16, 8, 12, 132, dst, 0);
        FrameUniformsLayout.FrameUniforms submergedDecoded = FrameUniformsLayout.readFrom(dst, 0);
        assertTrue(
                FrameUniformsLayout.isCameraSubmerged(submergedDecoded.flags()),
                "Submerged camera must pack FRAME_FLAG_CAMERA_SUBMERGED into FrameUniforms.binAndDebug.z bit 4");
    }
}
