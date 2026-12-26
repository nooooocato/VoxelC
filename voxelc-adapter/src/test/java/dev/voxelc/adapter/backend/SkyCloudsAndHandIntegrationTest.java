package dev.voxelc.adapter.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.dynamic.DynamicCategory;
import dev.voxelc.adapter.render.VoxelCRegistrySync;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Verifies CPU-side Skybox/Cloud uniform extraction, First-Person Hand HUD projection packing, and
 * 3-phase Stream 2 world/hand isolation.
 */
@Tag("integration")
final class SkyCloudsAndHandIntegrationTest {

    @Test
    void skyAndCloudExtractorPacksOverworldAndWrapsCloudTexels() {
        Matrix4f proj =
                new Matrix4f()
                        .setPerspective(
                                (float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 512.0f, true);
        Matrix4f revProj = RenderpearlCameraExtractor.ensureReversedZProjection(proj);
        Matrix4f viewRot = new Matrix4f().rotateY((float) Math.toRadians(35.0));
        Matrix4f combined = new Matrix4f(revProj).mul(viewRot);

        RenderpearlCameraExtractor.CapturedCameraFrame camFrame =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        combined,
                        3100.0,
                        72.0,
                        -450.0,
                        1920,
                        1080,
                        0.7f,
                        0.8f,
                        0.9f,
                        1.0f,
                        16.0f,
                        256.0f,
                        200.0f,
                        256.0f,
                        256.0f,
                        384.0f,
                        512.0f,
                        0.0f,
                        0.0f,
                        -1.0f,
                        viewRot,
                        RenderpearlCameraExtractor.extractFocalGainFromCombined(combined),
                        false);

        SkyAndCloudExtractor.CapturedSkyCloudState state =
                new SkyAndCloudExtractor.CapturedSkyCloudState(
                        SkyAndCloudUniformsLayout.SKY_MODE_OVERWORLD,
                        true,
                        0.25f,
                        3.39f,
                        0.25f,
                        3,
                        "waning_gibbous",
                        0.1f,
                        0.8f,
                        0.45f,
                        0.65f,
                        0.98f,
                        0.9f,
                        0.4f,
                        0.2f,
                        0.7f,
                        0.0f,
                        0.0f,
                        0.0f,
                        2,
                        192.0f,
                        160.0f,
                        0.95f,
                        0.96f,
                        1.0f,
                        0.8f,
                        1234L,
                        0.5f);

        SkyAndCloudExtractor.SkyTextureBindings tex =
                new SkyAndCloudExtractor.SkyTextureBindings(
                        7, 8, 9, 256, 256, 0.0f, 0.0f, 0.5f, 0.5f, 0.5f, 0.0f, 1.0f, 0.5f, 0.0f,
                        0.5f, 0.5f, 1.0f);

        SkyAndCloudUniformsLayout.SkyAndCloudUniforms uniforms =
                SkyAndCloudExtractor.buildUniforms(camFrame, state, tex);

        assertEquals(SkyAndCloudUniformsLayout.SKY_MODE_OVERWORLD, uniforms.atmosphere().skyMode());
        assertEquals(
                SkyAndCloudUniformsLayout.FLAG_DARK_DISC
                        | SkyAndCloudUniformsLayout.FLAG_CLOUDS_ENABLED
                        | SkyAndCloudUniformsLayout.FLAG_CLOUDS_FANCY,
                uniforms.atmosphere().flags());
        assertEquals(7, uniforms.sprites().celestialsSlot());
        assertEquals(8, uniforms.sprites().endSkySlot());
        assertEquals(9, uniforms.sprites().cloudsTexSlot());
        assertTrue(uniforms.clouds().wrapX() >= 0.0f && uniforms.clouds().wrapX() < 256.0f);
        assertTrue(uniforms.clouds().wrapZ() >= 0.0f && uniforms.clouds().wrapZ() < 256.0f);

        ByteBuffer buf =
                ByteBuffer.allocate(SkyAndCloudUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        SkyAndCloudUniformsLayout.writeTo(uniforms, buf, 0);
        SkyAndCloudUniformsLayout.SkyAndCloudUniforms decoded =
                SkyAndCloudUniformsLayout.readFrom(buf, 0);
        assertEquals(uniforms.atmosphere().skyMode(), decoded.atmosphere().skyMode());
        assertEquals(uniforms.atmosphere().flags(), decoded.atmosphere().flags());
        assertEquals(uniforms.clouds().wrapX(), decoded.clouds().wrapX(), 1e-5f);
        assertEquals(uniforms.clouds().wrapZ(), decoded.clouds().wrapZ(), 1e-5f);
        assertEquals(uniforms.sprites().cloudsTexSlot(), decoded.sprites().cloudsTexSlot());

        // Sun at angle=0 (noon) points straight up (+Y).
        Vector3f noon = SkyAndCloudExtractor.celestialDirection(0.0f);
        assertEquals(0.0f, noon.x(), 1e-5f);
        assertEquals(1.0f, noon.y(), 1e-5f);
        assertEquals(0.0f, noon.z(), 1e-5f);
    }

    @Test
    void skyAndCloudExtractorForcesNearestRepeatSamplerForCloudTexture() throws IOException {
        String src =
                Files.readString(
                        Path.of(
                                "src/client/java/dev/voxelc/adapter/backend/SkyAndCloudExtractor.java"),
                        StandardCharsets.UTF_8);
        String normalized = src.replaceAll("\\s+", " ");
        assertFalse(
                normalized.contains("cloudsTex.getSampler()"),
                "SkyAndCloudExtractor must not inherit cloudsTex.getSampler(); it must force nearestRepeat for zero-modulo DDA");
        assertTrue(
                normalized.contains(
                        "\"voxelc:sky/clouds\", cloudsTex.getTextureView(), nearestRepeat"),
                "SkyAndCloudExtractor must register voxelc:sky/clouds strictly with nearestRepeat");
    }

    @Test
    void handFrameUniformsApplyHudProjTimesViewRotationAndDisableFog() {
        Matrix4f worldProj =
                new Matrix4f()
                        .setPerspective(
                                (float) Math.toRadians(90.0), 16.0f / 9.0f, 0.05f, 256.0f, true);
        Matrix4f hudProj =
                new Matrix4f()
                        .setPerspective(
                                (float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 256.0f, true);
        Matrix4f viewRot =
                new Matrix4f()
                        .rotateX((float) Math.toRadians(-15.0))
                        .rotateY((float) Math.toRadians(40.0));

        Matrix4f worldCombined =
                new Matrix4f(RenderpearlCameraExtractor.ensureReversedZProjection(worldProj))
                        .mul(viewRot);
        RenderpearlCameraExtractor.CapturedCameraFrame camFrame =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        worldCombined,
                        10.5,
                        64.25,
                        -3.75,
                        1280,
                        720,
                        0.5f,
                        0.6f,
                        0.7f,
                        1.0f,
                        4.0f,
                        64.0f,
                        50.0f,
                        64.0f,
                        64.0f,
                        128.0f,
                        256.0f,
                        0.0f,
                        0.0f,
                        -1.0f,
                        viewRot,
                        RenderpearlCameraExtractor.extractFocalGainFromCombined(worldCombined),
                        false);

        ConfigTable config = ConfigTable.defaults();
        FrameUniformsLayout.FrameUniforms handFrame =
                RenderpearlCameraExtractor.buildHandFrameUniforms(
                        camFrame, hudProj, config, 1, 0, 12.5f, 1024.0f, 16, 8);

        Matrix4f expectedCombined =
                new Matrix4f(RenderpearlCameraExtractor.ensureReversedZProjection(hudProj))
                        .mul(viewRot);
        float[] expectedMat = new float[16];
        expectedCombined.get(expectedMat);

        assertArrayEquals(expectedMat, handFrame.camRelViewProj(), 1e-5f);
        assertEquals(0, handFrame.activeSectionSlots());
        assertEquals(0.0f, handFrame.camFracX());
        assertEquals(0.0f, handFrame.camFracY());
        assertEquals(0.0f, handFrame.camFracZ());
        assertTrue(handFrame.nearEpsilon() <= 0.02f);

        ShadingUniformsLayout.ShadingUniforms handShading =
                RenderpearlCameraExtractor.buildHandShadingUniforms(camFrame);
        assertTrue(handShading.fogEnvStart() >= 1_000_000.0f);
        assertTrue(handShading.fogRenderStart() >= 1_000_000.0f);
        assertEquals(0.0f, handShading.fogA());
    }

    @Test
    void registrySyncIsolatesWorldQuadsAndHandSubRangeUploads() {
        record UploadCall(int slot, int byteOffset, int byteLength) {}
        List<UploadCall> calls = new ArrayList<>();
        VoxelCRegistrySync sync =
                new VoxelCRegistrySync(
                        new DynamicQuadRingBuffer.DynamicQuadRingBackend() {
                            @Override
                            public void uploadSlot(int ringSlot, ByteBuffer src, int byteLength) {
                                calls.add(new UploadCall(ringSlot, 0, byteLength));
                            }

                            @Override
                            public void uploadSlotRange(
                                    int ringSlot, ByteBuffer src, int byteOffset, int byteLength) {
                                calls.add(new UploadCall(ringSlot, byteOffset, byteLength));
                            }
                        });
        sync.attachBindlessBackend((slot, view, sampler) -> {});

        sync.beginDynamicFrame(1L);
        assertTrue(sync.dynamicCollectionController().shouldIntercept(DynamicCategory.ENTITY));
        sync.recordDynamicQuad(dummyQuad(0));
        sync.recordDynamicQuad(dummyQuad(1));
        int worldBytes = sync.endDynamicFrameAndUpload();
        assertEquals(2 * GeneralQuadLayout.BYTE_SIZE, worldBytes);
        assertFalse(sync.dynamicCollectionController().shouldIntercept(DynamicCategory.ENTITY));

        int startOffset = sync.beginFirstPersonHand();
        assertEquals(2, startOffset);
        assertTrue(
                sync.dynamicCollectionController()
                        .shouldIntercept(DynamicCategory.FIRST_PERSON_HAND));
        assertFalse(sync.dynamicCollectionController().shouldIntercept(DynamicCategory.ENTITY));
        assertFalse(sync.dynamicCollectionController().shouldIntercept(DynamicCategory.PARTICLE));
        sync.recordDynamicQuad(dummyQuad(2));
        int handBytes = sync.endFirstPersonHandAndUpload(startOffset);
        assertEquals(GeneralQuadLayout.BYTE_SIZE, handBytes);
        assertFalse(
                sync.dynamicCollectionController()
                        .shouldIntercept(DynamicCategory.FIRST_PERSON_HAND));

        assertEquals(2, calls.size());
        assertEquals(0, calls.getFirst().byteOffset());
        assertEquals(2 * GeneralQuadLayout.BYTE_SIZE, calls.getFirst().byteLength());
        assertEquals(2 * GeneralQuadLayout.BYTE_SIZE, calls.get(1).byteOffset());
        assertEquals(GeneralQuadLayout.BYTE_SIZE, calls.get(1).byteLength());
    }

    private static GeneralQuadLayout.GeneralQuad dummyQuad(int seed) {
        return new GeneralQuadLayout.GeneralQuad(
                0.0f,
                0.0f,
                -2.0f,
                seed,
                1.0f,
                0.0f,
                0.0f,
                0xFFFFFFFF,
                0.0f,
                1.0f,
                0.0f,
                0xF000F0,
                0.0f,
                0.0f,
                1.0f,
                0.0f,
                0.0f,
                1.0f,
                0,
                0);
    }
}
