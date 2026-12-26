package dev.voxelc.debug.fabric.xray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.debug.core.xray.PixelXRayReport;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Unit tests verifying {@link PixelXRayJsonFormatter} serializes {@code gpu.lodProbe}. */
final class PixelXRayJsonFormatterTest {

    @Test
    void serializesFiniteAndNoneLodProbeIntoValidJson() {
        PixelXRayReport.LodProbe probe =
                new PixelXRayReport.LodProbe(1.75f, 10, 512, 512, "MIP_1", -1);
        PixelXRayReport report =
                new PixelXRayReport(
                        true,
                        "",
                        "",
                        640,
                        360,
                        20,
                        11,
                        1280,
                        720,
                        false,
                        0x1234L,
                        0.02f,
                        1L,
                        0,
                        1,
                        2,
                        0,
                        0,
                        0,
                        1.0,
                        2.0,
                        3.0,
                        0.5f,
                        0.5f,
                        0.5f,
                        0.5f,
                        0.01f,
                        0f,
                        0f,
                        0.01f,
                        7,
                        0,
                        0,
                        0,
                        15,
                        15,
                        0,
                        0,
                        0,
                        -1,
                        -1,
                        MacroMaskHeaderLayout.MaskClassification.OPAQUE,
                        "TIER_A(pool=0,layer=1)",
                        List.of(),
                        Map.of(),
                        probe,
                        "md");

        String json =
                PixelXRayJsonFormatter.buildResponseJson(
                        640, 360, 359, 1280, 720, report, null, null, "", null);
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        JsonObject lodProbe = root.getAsJsonObject("gpu").getAsJsonObject("lodProbe");
        assertEquals(1.75, lodProbe.get("computedMipLod").getAsDouble(), 1e-5);
        assertEquals(10, lodProbe.get("mipCount").getAsInt());
        assertEquals(512, lodProbe.get("texelWidth").getAsInt());
        assertEquals(512, lodProbe.get("texelHeight").getAsInt());
        assertEquals("MIP_1", lodProbe.get("mipBand").getAsString());
        assertEquals(-1, lodProbe.get("clipmapLod").getAsInt());

        PixelXRayReport skyReport = PixelXRayReport.error("SKY_TEST", "none", 0, 0, 1280, 720);
        String skyJson =
                PixelXRayJsonFormatter.buildResponseJson(
                        0, 0, 719, 1280, 720, skyReport, null, null, "", null);
        JsonObject skyLod =
                JsonParser.parseString(skyJson)
                        .getAsJsonObject()
                        .getAsJsonObject("gpu")
                        .getAsJsonObject("lodProbe");
        assertTrue(
                skyLod.get("computedMipLod").isJsonNull(),
                "NaN computedMipLod must serialize as JSON null");
        assertEquals("NONE", skyLod.get("mipBand").getAsString());
        assertEquals(-1, skyLod.get("clipmapLod").getAsInt());
    }

    @Test
    void parsesBatchPixelCoordinateArraysAndObjectsAndRejectsMalformedPayloads() {
        var coords =
                PixelXRayBatchHelper.parseBatchCoords(
                        JsonParser.parseString("[[640,360],{\"x\":120,\"y\":240}]")
                                .getAsJsonArray());
        assertEquals(2, coords.size());
        assertEquals(640, coords.get(0).x());
        assertEquals(360, coords.get(0).y());
        assertEquals(120, coords.get(1).x());
        assertEquals(240, coords.get(1).y());

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        PixelXRayBatchHelper.parseBatchCoords(
                                JsonParser.parseString("[]").getAsJsonArray()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        PixelXRayBatchHelper.parseBatchCoords(
                                JsonParser.parseString("[[640]]").getAsJsonArray()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        PixelXRayBatchHelper.parseBatchCoords(
                                JsonParser.parseString("[{\"x\":10}]").getAsJsonArray()));
    }
}
