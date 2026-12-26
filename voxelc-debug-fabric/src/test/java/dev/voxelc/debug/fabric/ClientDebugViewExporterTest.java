package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link ClientDebugViewExporter#parseRequestedViews(String)}. */
final class ClientDebugViewExporterTest {

    @Test
    void parsesAllSingleCsvAndRejectsInvalidOrOffModes() {
        List<DebugViewMode> expectedEnabled =
                Arrays.stream(DebugViewMode.values()).filter(DebugViewMode::isEnabled).toList();
        List<DebugViewMode> all = ClientDebugViewExporter.parseRequestedViews("all");
        assertEquals(
                expectedEnabled,
                all,
                "all must cover every enabled DebugViewMode in declaration order");

        List<DebugViewMode> singleLod =
                ClientDebugViewExporter.parseRequestedViews("TEXTURE_MIP_LOD");
        assertEquals(List.of(DebugViewMode.TEXTURE_MIP_LOD), singleLod);

        List<DebugViewMode> geoLod = ClientDebugViewExporter.parseRequestedViews("GEOMETRY_LOD");
        assertEquals(List.of(DebugViewMode.GEOMETRY_LOD), geoLod);

        List<DebugViewMode> subset =
                ClientDebugViewExporter.parseRequestedViews(
                        "wireframe, tile_heatmap, uv_ao, wireframe");
        assertEquals(
                List.of(DebugViewMode.WIREFRAME, DebugViewMode.TILE_HEATMAP, DebugViewMode.UV_AO),
                subset);

        assertThrows(
                IllegalArgumentException.class,
                () -> ClientDebugViewExporter.parseRequestedViews("off"));
        IllegalArgumentException invalid =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> ClientDebugViewExporter.parseRequestedViews("nonexistent_view"));
        for (DebugViewMode mode : expectedEnabled) {
            assertTrue(
                    invalid.getMessage().contains(mode.name().toLowerCase(Locale.ROOT)),
                    "error message must dynamically list " + mode.name());
        }
    }
}
