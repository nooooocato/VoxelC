package dev.voxelc.core.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * FR-1: micro-quad routing thresholds are runtime values carried in {@code
 * FrameUniforms.tuningParams} (offset 256), not compile-time macros.
 *
 * <p>{@code FrameUniforms} grew 256 to 272 bytes under a user-approved one-off deviation so
 * device-adaptive tunables have room to grow without another layout change. Its low 16 flag bits
 * stay reserved so an emergency flag still needs no re-layout.
 */
class FrameUniformsTuningParamsTest {

    @Test
    void containerGrewByExactlyOneVec4ForTuningParams() {
        assertEquals(336, FrameUniformsLayout.BYTE_SIZE);
        assertEquals(256, FrameUniformsLayout.OFFSET_TUNING_PARAMS);
        assertEquals(272, FrameUniformsLayout.OFFSET_PREV_CAM_REL_VIEW_PROJ);
        assertEquals(
                64,
                FrameUniformsLayout.BYTE_SIZE - FrameUniformsLayout.OFFSET_PREV_CAM_REL_VIEW_PROJ);
        assertEquals(
                0,
                FrameUniformsLayout.BYTE_SIZE % FrameUniformsLayout.ALIGNMENT,
                "std140/std430 uniform blocks must stay 16-byte aligned");
    }

    @Test
    void microThresholdsRoundTripThroughTuningParams() {
        FrameUniformsLayout.FrameUniforms uniforms = sample(20, 10, 384);

        ByteBuffer buffer =
                ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        FrameUniformsLayout.writeTo(uniforms, buffer, 0);
        FrameUniformsLayout.FrameUniforms decoded = FrameUniformsLayout.readFrom(buffer, 0);

        assertEquals(20, decoded.microMaxPixels());
        assertEquals(10, decoded.microCutoutMaxPixels());
        assertEquals(20, buffer.getInt(FrameUniformsLayout.OFFSET_TUNING_PARAMS));
        assertEquals(10, buffer.getInt(FrameUniformsLayout.OFFSET_TUNING_PARAMS + 4));
        assertEquals(
                0,
                buffer.getInt(FrameUniformsLayout.OFFSET_TUNING_PARAMS + 8),
                "reserved tuningParams.z stays zero");
        assertEquals(
                0,
                buffer.getInt(FrameUniformsLayout.OFFSET_TUNING_PARAMS + 12),
                "reserved tuningParams.w stays zero");
    }

    @Test
    void flagsCarryOnlyHeavyTileChunkAndLeaveLowHalfReserved() {
        int flags = FrameUniformsLayout.packFrameFlags(512);

        assertEquals(512, FrameUniformsLayout.decodeHeavyTileChunkQuads(flags));
        assertEquals(0, flags & 0xFFFF, "flags[15:0] must stay reserved at zero");
    }

    @Test
    void extremeValuesDoNotBleedBetweenFields() {
        assertEquals(
                0xFFFF,
                FrameUniformsLayout.decodeHeavyTileChunkQuads(
                        FrameUniformsLayout.packFrameFlags(0xFFFF)));
        assertEquals(0, FrameUniformsLayout.packFrameFlags(0));

        FrameUniformsLayout.FrameUniforms uniforms = sample(255, 255, 0xFFFF);
        ByteBuffer buffer =
                ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        FrameUniformsLayout.writeTo(uniforms, buffer, 0);
        FrameUniformsLayout.FrameUniforms decoded = FrameUniformsLayout.readFrom(buffer, 0);
        assertEquals(255, decoded.microMaxPixels());
        assertEquals(255, decoded.microCutoutMaxPixels());
        assertEquals(0xFFFF, FrameUniformsLayout.decodeHeavyTileChunkQuads(decoded.flags()));
    }

    @Test
    void outOfRangeValuesAreRejectedInsteadOfSilentlyTruncating() {
        assertThrows(
                IllegalArgumentException.class, () -> FrameUniformsLayout.packFrameFlags(65536));
        assertThrows(IllegalArgumentException.class, () -> FrameUniformsLayout.packFrameFlags(-1));
        assertThrows(IllegalArgumentException.class, () -> sample(256, 8, 256));
        assertThrows(IllegalArgumentException.class, () -> sample(16, 256, 256));
        assertThrows(IllegalArgumentException.class, () -> sample(-1, 8, 256));
    }

    @Test
    void lodFocalGainComputesAndRoundTripsThroughTuningParamsZ() {
        assertEquals(
                1.0f,
                FrameUniformsLayout.computeLodFocalGain(FrameUniformsLayout.REFERENCE_FOCAL_P11),
                1e-4f);
        float spyglassP11 = (float) (1.0 / Math.tan(Math.toRadians(3.5)));
        assertEquals(11.44f, FrameUniformsLayout.computeLodFocalGain(spyglassP11), 0.1f);
        assertEquals(
                FrameUniformsLayout.MIN_LOD_FOCAL_GAIN,
                FrameUniformsLayout.computeLodFocalGain(0.1f),
                1e-5f);
        assertEquals(
                FrameUniformsLayout.MAX_LOD_FOCAL_GAIN,
                FrameUniformsLayout.computeLodFocalGain(50.0f),
                1e-5f);
        assertEquals(1.0f, FrameUniformsLayout.computeLodFocalGain(Float.NaN), 1e-5f);
        assertEquals(1.0f, FrameUniformsLayout.decodeLodFocalGain(0), 1e-5f);

        int packed = FrameUniformsLayout.packLodFocalGain(9.25f);
        assertEquals(9.25f, FrameUniformsLayout.decodeLodFocalGain(packed), 1e-5f);
    }

    @Test
    void netherEntityLightFlagPacksAndUnpacksAlongsideCloudLayerFlag() {
        int both = FrameUniformsLayout.packFrameFlags(320, true, true);
        assertEquals(320, FrameUniformsLayout.decodeHeavyTileChunkQuads(both));
        assertEquals(true, FrameUniformsLayout.isCloudLayerActive(both));
        assertEquals(true, FrameUniformsLayout.isNetherEntityLight(both));

        int netherOnly = FrameUniformsLayout.packFrameFlags(128, false, true);
        assertEquals(128, FrameUniformsLayout.decodeHeavyTileChunkQuads(netherOnly));
        assertEquals(false, FrameUniformsLayout.isCloudLayerActive(netherOnly));
        assertEquals(true, FrameUniformsLayout.isNetherEntityLight(netherOnly));
    }

    private static FrameUniformsLayout.FrameUniforms sample(
            int microMaxPixels, int microCutoutMaxPixels, int heavyTileChunkQuads) {
        return FrameUniformsLayout.FrameUniforms.builder()
                .camRelViewProj(new float[16])
                .frustumPlanes(new float[24])
                .cameraSection(0, 0, 0, 0)
                .cameraFrac(0.0f, 0.0f, 0.0f, 128.0f)
                .viewport(1920, 1009, 60, 32)
                .binningAndDebug(
                        1_048_576,
                        0,
                        FrameUniformsLayout.packFrameFlags(heavyTileChunkQuads),
                        4_194_304)
                .timingAndClip(12.5f, 0.05f, 0.15f, 8192.0f)
                .hiZ(0, 1, 1920, 1009)
                .microThresholds(microMaxPixels, microCutoutMaxPixels)
                .build();
    }
}
