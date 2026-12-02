package dev.voxelc.adapter.backend;

import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import net.minecraft.world.level.block.RenderShape;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RenderpearlCameraAndSectionTest {

    @Test
    void buildsFrameAndShadingUniformsWithCorrectCamSecFracAndFrustumPlanes() {
        Matrix4f proj = new Matrix4f().perspective(
                (float) Math.toRadians(70.0),
                16.0f / 9.0f,
                0.05f,
                256.0f,
                true
        );
        // Reversed-Z Vulkan [0, 1] flip on Z
        Matrix4f reversedZProj = new Matrix4f(
                1, 0, 0, 0,
                0, 1, 0, 0,
                0, 0, -1, 0,
                0, 0, 1, 1
        ).mul(proj);

        RenderpearlCameraExtractor.CapturedCameraFrame frame = new RenderpearlCameraExtractor.CapturedCameraFrame(
                reversedZProj,
                -17.25, 64.5, 31.999999,
                1920, 1080,
                0.7f, 0.8f, 0.9f, 1.0f,
                100.0f, 200.0f, 120.0f, 220.0f, 256.0f, 384.0f,
                256.0f
        );

        TerrainConfig config = new TerrainConfig();
        FrameUniformsLayout.FrameUniforms fu = RenderpearlCameraExtractor.buildFrameUniforms(
                frame, config, 42, 5, 0, 12.5f, 4096.0f
        );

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

        ShadingUniformsLayout.ShadingUniforms su = RenderpearlCameraExtractor.buildShadingUniforms(frame);
        assertEquals(0.7f, su.fogR(), 1e-6f);
        assertEquals(100.0f, su.fogEnvStart(), 1e-6f);
        assertEquals(200.0f, su.fogEnvEnd(), 1e-6f);
        assertEquals(1.0f, su.targetIsReversedZ(), 1e-6f);

        // Cutout LOD config flows into FrameUniforms.tuningParams.zw and respects master disable (0)
        assertEquals(config.packCutoutLodDistances(), fu.cutoutLodDistances());
        assertEquals(config.packCutoutLodParams(), fu.cutoutLodParams());
        assertEquals(FrameUniformsLayout.CUTOUT_LOD_FLAG_ENABLE_ALL,
                FrameUniformsLayout.decodeCutoutLodFlags(fu.cutoutLodParams()));

        config.setCutoutLodEnabled(false);
        config.setCutoutLodShell1MaxDist(42);
        config.setCutoutLodOpaquePromoMaxPixels(10);
        FrameUniformsLayout.FrameUniforms disabledFu = RenderpearlCameraExtractor.buildFrameUniforms(
                frame, config, 42, 5, 0, 12.5f, 4096.0f
        );
        assertEquals(42, FrameUniformsLayout.decodeShell1MaxDist(disabledFu.cutoutLodDistances()));
        assertEquals(10, FrameUniformsLayout.decodeOpaquePromoMaxPixels(disabledFu.cutoutLodParams()));
        assertEquals(0, FrameUniformsLayout.decodeCutoutLodFlags(disabledFu.cutoutLodParams()));
    }

    @Test
    void sectionCompilerSuppressionPredicateHidesModelBlocksWithoutBlockEntities() {
        // Suppression OFF -> preserves MODEL
        assertEquals(
                RenderShape.MODEL,
                SectionCompileHooks.resolveSuppressedRenderShape(false, RenderShape.MODEL, false)
        );
        // Suppression ON + MODEL + no BlockEntity -> INVISIBLE
        assertEquals(
                RenderShape.INVISIBLE,
                SectionCompileHooks.resolveSuppressedRenderShape(true, RenderShape.MODEL, false)
        );
        // Suppression ON + BlockEntity -> preserves MODEL
        assertEquals(
                RenderShape.MODEL,
                SectionCompileHooks.resolveSuppressedRenderShape(true, RenderShape.MODEL, true)
        );
        // Suppression ON + already INVISIBLE -> INVISIBLE
        assertEquals(
                RenderShape.INVISIBLE,
                SectionCompileHooks.resolveSuppressedRenderShape(true, RenderShape.INVISIBLE, false)
        );
    }
}
