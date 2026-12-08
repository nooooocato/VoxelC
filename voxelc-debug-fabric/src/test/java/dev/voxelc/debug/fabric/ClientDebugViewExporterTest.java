package dev.voxelc.debug.fabric;

import dev.voxelc.api.DebugViewMode;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for {@link ClientDebugViewExporter#parseRequestedViews(String)}. */
final class ClientDebugViewExporterTest {

    @Test
    void parsesAllSingleCsvAndRejectsInvalidOrOffModes() {
        List<DebugViewMode> all = ClientDebugViewExporter.parseRequestedViews("all");
        assertEquals(10, all.size(), "all must cover all 10 enabled DebugViewModes");
        assertTrue(all.contains(DebugViewMode.WIREFRAME));
        assertTrue(all.contains(DebugViewMode.TILE_HEATMAP));
        assertTrue(all.contains(DebugViewMode.TEXTURE_MIP_LOD));
        assertTrue(all.contains(DebugViewMode.WHITE_AO));

        List<DebugViewMode> singleLod = ClientDebugViewExporter.parseRequestedViews("TEXTURE_MIP_LOD");
        assertEquals(List.of(DebugViewMode.TEXTURE_MIP_LOD), singleLod);

        List<DebugViewMode> subset = ClientDebugViewExporter.parseRequestedViews("wireframe, tile_heatmap, uv_ao, wireframe");
        assertEquals(List.of(DebugViewMode.WIREFRAME, DebugViewMode.TILE_HEATMAP, DebugViewMode.UV_AO), subset);

        assertThrows(IllegalArgumentException.class, () -> ClientDebugViewExporter.parseRequestedViews("off"));
        assertThrows(IllegalArgumentException.class, () -> ClientDebugViewExporter.parseRequestedViews("nonexistent_view"));
    }
}
