package dev.voxelc.adapter.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.config.ConfigResolver;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

class RenderpearlCameraAndSectionTest {

    @Test
    void buildsFrameAndShadingUniformsWithCorrectCamSecFracAndFrustumPlanes() {
        Matrix4f proj =
                new Matrix4f()
                        .perspective(
                                (float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 256.0f, true);
        // Reversed-Z Vulkan [0, 1] flip on Z
        Matrix4f reversedZProj =
                new Matrix4f(1, 0, 0, 0, 0, 1, 0, 0, 0, 0, -1, 0, 0, 0, 1, 1).mul(proj);

        RenderpearlCameraExtractor.CapturedCameraFrame frame =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        reversedZProj,
                        -17.25,
                        64.5,
                        31.999999,
                        1920,
                        1080,
                        0.7f,
                        0.8f,
                        0.9f,
                        1.0f,
                        100.0f,
                        200.0f,
                        120.0f,
                        220.0f,
                        256.0f,
                        384.0f,
                        256.0f);

        ConfigTable config = ConfigTable.defaults();
        FrameUniformsLayout.FrameUniforms fu =
                RenderpearlCameraExtractor.buildFrameUniforms(
                        frame, config, 42, 5, 0, 12.5f, 4096.0f);

        assertEquals(-2, fu.camSecX()); // floor(-17.25) = -18 -> floorDiv(-18, 16) = -2
        assertEquals(4, fu.camSecY());
        assertEquals(1, fu.camSecZ());
        assertEquals(14.75f, fu.camFracX(), 1e-4f);
        assertEquals(0.5f, fu.camFracY(), 1e-4f);
        assertTrue(fu.camFracZ() >= 0.0f && fu.camFracZ() < 16.0f);
        assertEquals(1920, fu.viewportWidth());
        assertEquals(1080, fu.viewportHeight());
        assertEquals(60, fu.numTilesX());
        assertEquals(34, fu.numTilesY());
        assertEquals(11, fu.hiZMipCount());
        assertEquals(42, fu.activeSectionSlots());
        assertEquals(5, fu.debugModeId());

        // All 6 frustum planes must be unit-length normals
        float[] planes = fu.frustumPlanes();
        for (int p = 0; p < 6; p++) {
            float nx = planes[p * 4];
            float ny = planes[p * 4 + 1];
            float nz = planes[p * 4 + 2];
            double len = Math.sqrt(nx * nx + ny * ny + nz * nz);
            assertEquals(1.0, len, 1e-4, "Plane " + p + " must be normalized");
        }

        ShadingUniformsLayout.ShadingUniforms su =
                RenderpearlCameraExtractor.buildShadingUniforms(frame);
        assertEquals(0.7f, su.fogR(), 1e-6f);
        assertEquals(100.0f, su.fogEnvStart(), 1e-6f);
        assertEquals(200.0f, su.fogEnvEnd(), 1e-6f);
        assertEquals(1.0f, su.targetIsReversedZ(), 1e-6f);

        // Cutout LOD master toggle flows into FrameUniforms.tuningParams.w and resolution-coupled
        // physical focal scale S_micro flows into tuningParams.z (1080p 70 deg -> 0.75x of 1440p
        // reference)
        assertEquals(0.75f, FrameUniformsLayout.decodeLodFocalGain(fu.cutoutLodDistances()), 2e-3f);
        assertEquals(
                0.75f * FrameUniformsLayout.REFERENCE_MICRO_SCALE,
                FrameUniformsLayout.decodeMicroFocalScale(fu.cutoutLodDistances()),
                1.0f);
        assertEquals(ConfigResolver.packCutoutLodParams(config), fu.cutoutLodParams());
        assertEquals(
                FrameUniformsLayout.CUTOUT_LOD_FLAG_ENABLE_ALL,
                (fu.cutoutLodParams() >>> 24) & 0xFF);

        // Verify equal-pixel-error resolution coupling: 720p (0.5x) < 1440p (1.0x) < 4K (1.5x)
        RenderpearlCameraExtractor.CapturedCameraFrame frame720p =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        reversedZProj,
                        0,
                        64,
                        0,
                        1280,
                        720,
                        0.7f,
                        0.8f,
                        0.9f,
                        1.0f,
                        100.0f,
                        200.0f,
                        120.0f,
                        220.0f,
                        256.0f,
                        384.0f,
                        256.0f);
        RenderpearlCameraExtractor.CapturedCameraFrame frame1440p =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        reversedZProj,
                        0,
                        64,
                        0,
                        2560,
                        1440,
                        0.7f,
                        0.8f,
                        0.9f,
                        1.0f,
                        100.0f,
                        200.0f,
                        120.0f,
                        220.0f,
                        256.0f,
                        384.0f,
                        256.0f);
        RenderpearlCameraExtractor.CapturedCameraFrame frame4k =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        reversedZProj,
                        0,
                        64,
                        0,
                        3840,
                        2160,
                        0.7f,
                        0.8f,
                        0.9f,
                        1.0f,
                        100.0f,
                        200.0f,
                        120.0f,
                        220.0f,
                        256.0f,
                        384.0f,
                        256.0f);
        float gain720 =
                FrameUniformsLayout.decodeLodFocalGain(
                        RenderpearlCameraExtractor.buildFrameUniforms(
                                        frame720p, config, 42, 5, 0, 12.5f, 4096.0f)
                                .cutoutLodDistances());
        float gain1440 =
                FrameUniformsLayout.decodeLodFocalGain(
                        RenderpearlCameraExtractor.buildFrameUniforms(
                                        frame1440p, config, 42, 5, 0, 12.5f, 4096.0f)
                                .cutoutLodDistances());
        float gain4k =
                FrameUniformsLayout.decodeLodFocalGain(
                        RenderpearlCameraExtractor.buildFrameUniforms(
                                        frame4k, config, 42, 5, 0, 12.5f, 4096.0f)
                                .cutoutLodDistances());
        assertEquals(0.5f, gain720, 2e-3f);
        assertEquals(1.0f, gain1440, 2e-3f);
        assertEquals(1.5f, gain4k, 2e-3f);

        Matrix4f spyglassProj =
                new Matrix4f()
                        .perspective(
                                (float) Math.toRadians(7.0), 16.0f / 9.0f, 0.05f, 256.0f, true);
        RenderpearlCameraExtractor.CapturedCameraFrame spyglassFrame =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        spyglassProj,
                        0,
                        64,
                        0,
                        1920,
                        1080,
                        0.7f,
                        0.8f,
                        0.9f,
                        1.0f,
                        100.0f,
                        200.0f,
                        120.0f,
                        220.0f,
                        256.0f,
                        384.0f,
                        256.0f);
        FrameUniformsLayout.FrameUniforms spyFu =
                RenderpearlCameraExtractor.buildFrameUniforms(
                        spyglassFrame, config, 42, 5, 0, 12.5f, 4096.0f);
        assertTrue(FrameUniformsLayout.decodeLodFocalGain(spyFu.cutoutLodDistances()) > 8.0f);

        config.setBool(ConfigKey.CUTOUT_LOD_ENABLED, false, ConfigKey.LAYER_SESSION);
        FrameUniformsLayout.FrameUniforms disabledFu =
                RenderpearlCameraExtractor.buildFrameUniforms(
                        frame, config, 42, 5, 0, 12.5f, 4096.0f);
        assertEquals(0, (disabledFu.cutoutLodParams() >>> 24) & 0xFF);
        assertFalse(FrameUniformsLayout.isNetherEntityLight(disabledFu.flags()));

        RenderpearlCameraExtractor.CapturedCameraFrame netherFrame =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        reversedZProj,
                        0,
                        64,
                        0,
                        1920,
                        1080,
                        0.2f,
                        0.03f,
                        0.03f,
                        1.0f,
                        10.0f,
                        96.0f,
                        120.0f,
                        220.0f,
                        256.0f,
                        384.0f,
                        256.0f,
                        0.0f,
                        0.0f,
                        -1.0f,
                        new Matrix4f(),
                        1.0f,
                        true);
        FrameUniformsLayout.FrameUniforms netherWorldFu =
                RenderpearlCameraExtractor.buildFrameUniforms(
                        netherFrame,
                        config,
                        42,
                        0,
                        FrameUniformsLayout.packFrameFlags(512),
                        1.0f,
                        4096.0f);
        FrameUniformsLayout.FrameUniforms netherHandFu =
                RenderpearlCameraExtractor.buildHandFrameUniforms(
                        netherFrame,
                        reversedZProj,
                        config,
                        0,
                        FrameUniformsLayout.packFrameFlags(512),
                        1.0f,
                        4096.0f,
                        16,
                        8);
        assertTrue(FrameUniformsLayout.isNetherEntityLight(netherWorldFu.flags()));
        assertTrue(FrameUniformsLayout.isNetherEntityLight(netherHandFu.flags()));
        assertEquals(512, FrameUniformsLayout.decodeHeavyTileChunkQuads(netherWorldFu.flags()));
    }
}
