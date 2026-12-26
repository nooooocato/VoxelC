package dev.voxelc.core.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

class UniformsAndDiagnosticsLayoutTest {

    @Test
    void frameUniformsLayoutOffsetsValidationAndHiZPatch() {
        assertEquals(336, FrameUniformsLayout.BYTE_SIZE);
        assertEquals(16, FrameUniformsLayout.ALIGNMENT);
        assertEquals(4_194_304, FrameUniformsLayout.MAX_RASTER_QUADS);
        assertEquals(16_384, FrameUniformsLayout.MAX_RESIDENT_SECTIONS);
        assertEquals(0, FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ);
        assertEquals(64, FrameUniformsLayout.OFFSET_FRUSTUM_PLANES);
        assertEquals(160, FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS);
        assertEquals(176, FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST);
        assertEquals(192, FrameUniformsLayout.OFFSET_VIEWPORT_AND_TILES);
        assertEquals(208, FrameUniformsLayout.OFFSET_BIN_AND_DEBUG);
        assertEquals(224, FrameUniformsLayout.OFFSET_TIMING_AND_CLIP);
        assertEquals(240, FrameUniformsLayout.OFFSET_HIZ_PARAMS);
        assertEquals(272, FrameUniformsLayout.OFFSET_PREV_CAM_REL_VIEW_PROJ);

        assertEquals(60, FrameUniformsLayout.tileCount(1920));
        assertEquals(34, FrameUniformsLayout.tileCount(1080));

        float[] mat = new float[16];
        mat[0] = 1f;
        mat[5] = 1f;
        mat[10] = 1f;
        mat[15] = 1f;
        float[] planes = new float[24];
        planes[0] = 1f;
        planes[23] = -5f;

        FrameUniformsLayout.FrameUniforms uniforms =
                FrameUniformsLayout.FrameUniforms.builder()
                        .camRelViewProj(mat)
                        .frustumPlanes(planes)
                        .cameraSection(10, 4, -8, 16_384)
                        .cameraFrac(3.5f, 12.25f, 0.0f, 512.0f)
                        .viewport(1920, 1080, 60, 34)
                        .binningAndDebug(2_097_152, 5, 1, FrameUniformsLayout.MAX_RASTER_QUADS)
                        .timingAndClip(12.5f, 0.05f, 0.15f, 10_240.0f)
                        .hiZ(1, 8, 1920, 1080)
                        .microThresholds(24, 12)
                        .build();

        ByteBuffer buf =
                ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        FrameUniformsLayout.writeTo(uniforms, buf, 0);
        assertEquals(1.0f, buf.getFloat(0));
        assertEquals(-5.0f, buf.getFloat(64 + 23 * 4));
        assertEquals(16_384, buf.getInt(172));
        assertEquals(FrameUniformsLayout.MAX_RASTER_QUADS, buf.getInt(220));
        assertEquals(1, buf.getInt(240));
        assertEquals(24, buf.getInt(FrameUniformsLayout.OFFSET_TUNING_PARAMS));
        assertEquals(12, buf.getInt(FrameUniformsLayout.OFFSET_TUNING_PARAMS + 4));
        assertEquals(uniforms, FrameUniformsLayout.readFrom(buf, 0));

        // tuningParams.z (lodFocalGain float bits) and tuningParams.w (dither band + master LOD
        // flags)
        int lodFocalGainBits = FrameUniformsLayout.packLodFocalGain(1.5f);
        int lodParams =
                ((FrameUniformsLayout.DEFAULT_DITHER_HALF_BAND_METERS & 0xFF) << 16)
                        | ((FrameUniformsLayout.CUTOUT_LOD_FLAG_ENABLE_ALL & 0xFF) << 24);
        assertEquals(1.5f, FrameUniformsLayout.decodeLodFocalGain(lodFocalGainBits), 1e-6f);
        assertEquals(FrameUniformsLayout.CUTOUT_LOD_FLAG_ENABLE_ALL, (lodParams >>> 24) & 0xFF);

        FrameUniformsLayout.FrameUniforms lodUniforms =
                FrameUniformsLayout.FrameUniforms.builder()
                        .camRelViewProj(mat)
                        .frustumPlanes(planes)
                        .cameraSection(10, 4, -8, 16_384)
                        .cameraFrac(3.5f, 12.25f, 0.0f, 512.0f)
                        .viewport(1920, 1080, 60, 34)
                        .binningAndDebug(2_097_152, 5, 1, FrameUniformsLayout.MAX_RASTER_QUADS)
                        .timingAndClip(12.5f, 0.05f, 0.15f, 10_240.0f)
                        .hiZ(1, 8, 1920, 1080)
                        .lodTuning(24, 12, lodFocalGainBits, lodParams)
                        .build();
        FrameUniformsLayout.writeTo(lodUniforms, buf, 0);
        assertEquals(lodFocalGainBits, buf.getInt(FrameUniformsLayout.OFFSET_TUNING_PARAMS + 8));
        assertEquals(lodParams, buf.getInt(FrameUniformsLayout.OFFSET_TUNING_PARAMS + 12));
        assertEquals(lodUniforms, FrameUniformsLayout.readFrom(buf, 0));

        FrameUniformsLayout.patchHiZPhaseMode(buf, 0, 2);
        assertEquals(2, buf.getInt(FrameUniformsLayout.OFFSET_HIZ_PARAMS));

        // Overflow checks (22-bit ABI ownerSlot cap + MAX_RASTER_QUADS)
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        FrameUniformsLayout.FrameUniforms.builder()
                                .camRelViewProj(mat)
                                .frustumPlanes(planes)
                                .cameraSection(0, 0, 0, PrimId.ABI_MAX_OWNER_SLOTS + 1)
                                .cameraFrac(0f, 0f, 0f, 256f)
                                .viewport(1920, 1080, 60, 34)
                                .binningAndDebug(2_097_152, 5, 0, 2_097_152)
                                .timingAndClip(0f, 0.05f, 0.15f, 4096f)
                                .hiZ(0, 1, 1920, 1080)
                                .microThresholds(16, 8)
                                .build());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        FrameUniformsLayout.FrameUniforms.builder()
                                .camRelViewProj(mat)
                                .frustumPlanes(planes)
                                .cameraSection(0, 0, 0, 100)
                                .cameraFrac(0f, 0f, 0f, 256f)
                                .viewport(1920, 1080, 60, 34)
                                .binningAndDebug(
                                        2_097_152, 5, 0, FrameUniformsLayout.MAX_RASTER_QUADS + 1)
                                .timingAndClip(0f, 0.05f, 0.15f, 4096f)
                                .hiZ(0, 1, 1920, 1080)
                                .microThresholds(16, 8)
                                .build());
    }

    @Test
    void shadingUniformsLayout80BytesAndVanillaOverworldDefaults() {
        assertEquals(80, ShadingUniformsLayout.BYTE_SIZE);
        assertEquals(16, ShadingUniformsLayout.ALIGNMENT);
        assertEquals(0, ShadingUniformsLayout.OFFSET_FOG_COLOR);
        assertEquals(16, ShadingUniformsLayout.OFFSET_FOG_DISTANCES);
        assertEquals(32, ShadingUniformsLayout.OFFSET_FOG_AND_SKY);
        assertEquals(48, ShadingUniformsLayout.OFFSET_SHADE_XY);
        assertEquals(64, ShadingUniformsLayout.OFFSET_SHADE_Z_AND_DEPTH);

        ShadingUniformsLayout.ShadingUniforms defaults =
                ShadingUniformsLayout.vanillaOverworldDefaults();
        ByteBuffer buf =
                ByteBuffer.allocate(ShadingUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        ShadingUniformsLayout.writeTo(defaults, buf, 0);

        assertEquals(0.75f, buf.getFloat(0));
        assertEquals(0.84f, buf.getFloat(4));
        assertEquals(1.0f, buf.getFloat(8));
        assertEquals(1.0f, buf.getFloat(12));
        assertEquals(192.0f, buf.getFloat(16));
        assertEquals(256.0f, buf.getFloat(20));
        assertEquals(192.0f, buf.getFloat(24));
        assertEquals(256.0f, buf.getFloat(28));
        assertEquals(256.0f, buf.getFloat(32));
        assertEquals(384.0f, buf.getFloat(36));
        assertEquals(1.0f, buf.getFloat(40));
        assertEquals(0.05f, buf.getFloat(44));
        assertEquals(0.60f, buf.getFloat(48));
        assertEquals(0.60f, buf.getFloat(52));
        assertEquals(1.00f, buf.getFloat(56));
        assertEquals(0.50f, buf.getFloat(60));
        assertEquals(0.80f, buf.getFloat(64));
        assertEquals(0.80f, buf.getFloat(68));
        assertEquals(512.0f, buf.getFloat(72));
        assertEquals(0.0f, buf.getFloat(76));
        assertEquals(defaults, ShadingUniformsLayout.readFrom(buf, 0));
    }

    @Test
    void gpuDiagnosticCounters80BytesSentinelsAndDerivedFormulas() {
        assertEquals(80, GpuDiagnosticCountersLayout.BYTE_SIZE);
        assertEquals(20, GpuDiagnosticCountersLayout.COUNTER_COUNT);
        assertEquals(0xFFFFFFFF, GpuDiagnosticCountersLayout.UNSET_SENTINEL);
        assertTrue(GpuDiagnosticCountersLayout.ROUTING_COUNTERS_WIRED);

        ByteBuffer buf =
                ByteBuffer.allocate(GpuDiagnosticCountersLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        GpuDiagnosticCountersLayout.writeClearInitialState(buf, 0);

        for (int i = 0; i < 20; i++) {
            int expected = (i == 15 || i == 16) ? 0xFFFFFFFF : 0;
            assertEquals(expected, buf.getInt(i * 4));
        }

        GpuDiagnosticCountersLayout.GpuDiagnosticCounters cleared =
                GpuDiagnosticCountersLayout.readFrom(buf, 0);
        assertEquals(0L, cleared.minActiveTileQuads());
        assertFalse(cleared.minActiveTileQuadsMeasured());
        assertEquals(-1, cleared.heaviestTileId());
        assertFalse(cleared.heaviestTileIdMeasured());

        // Populate realistic values including tile 0 as heaviestTileId
        buf.putInt(GpuDiagnosticCountersLayout.IDX_VISIBLE_SECTIONS * 4, 300);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_CULLED_SECTIONS * 4, 100);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_BINNED_QUADS * 4, 50_000);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_MAX_TILE_QUADS * 4, 400);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_ACTIVE_TILES * 4, 200);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_TOTAL_TILE_QUADS_SUM * 4, 20_000);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_HIZ_CULLED_SECTIONS * 4, 150);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_HIZ_RESURRECTED_SECTIONS * 4, 50);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_MICRO_RASTERIZED_QUADS * 4, 10_000);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_SPLIT_HEAVY_TILES * 4, 3);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_CUTOUT_MASK_HITS * 4, 80_000);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_SUBBLOCK_EARLY_Z_PRUNED * 4, 1_500);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_MIN_ACTIVE_TILE_QUADS * 4, 12);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_HEAVIEST_TILE_ID * 4, 0);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_SUBBLOCK_SLOTS_TESTED * 4, 1_000);
        buf.putInt(GpuDiagnosticCountersLayout.IDX_SUBBLOCK_SLOTS_ACCEPTED * 4, 250);

        GpuDiagnosticCountersLayout.GpuDiagnosticCounters c =
                GpuDiagnosticCountersLayout.readFrom(buf, 0);
        assertEquals(0, c.heaviestTileId());
        assertTrue(c.heaviestTileIdMeasured());
        assertEquals(12L, c.minActiveTileQuads());
        assertTrue(c.minActiveTileQuadsMeasured());
        assertEquals(100.0, c.avgTileQuads(), 1e-9);
        assertEquals(25.0, c.hiZCullRatePercent(), 1e-9);
        assertEquals(388L, c.tileWorkImbalanceQuads());
        assertEquals(25.0, c.subblockAcceptRatePercent(), 1e-9);

        long expectedBytes =
                1920L * 1080L * 48L + 400L * 32L + 50_000L * 12L + 10_000L * 16L + 4096L;
        assertEquals(expectedBytes, c.estimateBandwidthBytes(true, 1920, 1080, 4096L));
        assertEquals(4096L, c.estimateBandwidthBytes(false, 1920, 1080, 4096L));
        assertEquals(
                (expectedBytes / 1e9) / (2.0 / 1000.0),
                GpuDiagnosticCountersLayout.estimateBandwidthGbps(expectedBytes, 2.0, 1.5),
                1e-9);
        // 50 us floor when gpuWindowMs < 0.05
        assertEquals(
                (1_000_000L / 1e9) / (0.05 / 1000.0),
                GpuDiagnosticCountersLayout.estimateBandwidthGbps(1_000_000L, 0.0, 0.01),
                1e-9);
    }
}
