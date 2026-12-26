package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link SectionUploadPayload}, grouped {@link
 * SkyAndCloudUniformsLayout.SkyAndCloudUniforms}, and removal of zero-sidecar {@link
 * SectionMetaLayout#computeSortedBounds} overloads.
 */
final class SectionUploadAndLayoutRefactorTest {

    @Test
    void sectionUploadPayloadDrivesVmaRegionArenaUploadCleanly() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 128, 16)) {
            ByteBuffer voxelBuf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer lightBuf =
                    ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                            .order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer biomeBuf =
                    ByteBuffer.allocate(SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION)
                            .order(ByteOrder.LITTLE_ENDIAN);

            SectionUploadPayload payload =
                    SectionUploadPayload.builder(
                                    new VmaRegionArena.SectionKey(3, 4, 5), 7L, _ -> true, _ -> 1)
                            .voxelQuads(voxelBuf, 2)
                            .lightGrid(lightBuf)
                            .biomePalette(biomeBuf)
                            .hasTranslucent(true)
                            .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                            .build();

            VmaRegionArena.ResidentSection resident = arena.uploadSection(payload);
            assertNotNull(resident);
            assertEquals(2, resident.voxelQuadCount());
            assertEquals(7L, resident.lastUsedFrame());
            assertTrue(arena.containsSection(3, 4, 5));
        }
    }

    @Test
    void skyAndCloudUniformsGroupsFieldsIntoCohesiveSubRecordsAndBuilder() {
        float[] invVp =
                new float[] {
                    1f, 0f, 0f, 0f,
                    0f, 1f, 0f, 0f,
                    0f, 0f, 1f, 0f,
                    0f, 0f, 0f, 1f
                };
        var atmosphere =
                new SkyAndCloudUniformsLayout.SkyAtmosphere(
                        0.2f,
                        0.4f,
                        0.9f,
                        SkyAndCloudUniformsLayout.SKY_MODE_OVERWORLD,
                        0.8f,
                        0.3f,
                        0.1f,
                        0.5f,
                        0.05f,
                        SkyAndCloudUniformsLayout.FLAG_CLOUDS_ENABLED);
        var lighting =
                new SkyAndCloudUniformsLayout.CelestialLighting(
                        0f, 1f, 0f, 0.25f, 0f, -1f, 0f, 3, 1.2f, 0.1f, 0f, 0f, 1f);
        var stars =
                new SkyAndCloudUniformsLayout.StarBasis(1f, 0f, 0f, 0.7f, 0f, 1f, 0f, 0f, 0f, 1f);
        var clouds =
                new SkyAndCloudUniformsLayout.CloudConfig(
                        1f, 0.95f, 0.9f, 0.85f, 192f, 70f, 12f, 24f, 256f, 256f, 384f, 12f, 4f);
        var sprites =
                new SkyAndCloudUniformsLayout.CelestialSprites(
                        0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f, 0.7f, 0.8f, 0.0f, 0.0f, 1.0f, 1.0f, 11,
                        22, 33, 0, 0.30f, 0.20f);

        SkyAndCloudUniformsLayout.SkyAndCloudUniforms built =
                SkyAndCloudUniformsLayout.builder()
                        .invCamRelViewProj(invVp)
                        .atmosphere(atmosphere)
                        .lighting(lighting)
                        .stars(stars)
                        .clouds(clouds)
                        .sprites(sprites)
                        .build();

        assertEquals(
                6,
                SkyAndCloudUniformsLayout.SkyAndCloudUniforms.class.getRecordComponents().length);
        assertEquals(atmosphere, built.atmosphere());
        assertEquals(lighting, built.lighting());
        assertEquals(stars, built.stars());
        assertEquals(clouds, built.clouds());
        assertEquals(sprites, built.sprites());

        ByteBuffer buf =
                ByteBuffer.allocate(SkyAndCloudUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        SkyAndCloudUniformsLayout.writeTo(built, buf, 0);
        SkyAndCloudUniformsLayout.SkyAndCloudUniforms decoded =
                SkyAndCloudUniformsLayout.readFrom(buf, 0);
        assertEquals(atmosphere, decoded.atmosphere());
        assertEquals(lighting, decoded.lighting());
        assertEquals(stars, decoded.stars());
        assertEquals(clouds, decoded.clouds());
        assertEquals(sprites, decoded.sprites());
    }

    @Test
    void sectionMetaLayoutExposesSingleSidecarFreeComputeSortedBoundsOverload() {
        List<Method> overloads =
                Arrays.stream(SectionMetaLayout.class.getDeclaredMethods())
                        .filter(m -> "computeSortedBounds".equals(m.getName()))
                        .toList();
        assertEquals(
                1,
                overloads.size(),
                "Only the single sidecar-free computeSortedBounds(List) overload may exist on SectionMetaLayout");
        assertEquals(1, overloads.getFirst().getParameterCount());
    }
}
