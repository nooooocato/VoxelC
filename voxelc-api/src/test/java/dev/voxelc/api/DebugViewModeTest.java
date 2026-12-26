package dev.voxelc.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class DebugViewModeTest {

    @Test
    void matchesSpecCycleOrderAndCount() {
        List<DebugViewMode> expectedOrder =
                List.of(
                        DebugViewMode.OFF,
                        DebugViewMode.SHADED,
                        DebugViewMode.NORMAL_MATERIAL,
                        DebugViewMode.REVERSED_Z_DEPTH,
                        DebugViewMode.TILE_HEATMAP,
                        DebugViewMode.SECTION_BOUNDARY,
                        DebugViewMode.UV_AO,
                        DebugViewMode.HIZ_PYRAMID,
                        DebugViewMode.WIREFRAME,
                        DebugViewMode.TEXTURE_MIP_LOD,
                        DebugViewMode.GEOMETRY_LOD,
                        DebugViewMode.WHITE_AO);
        assertEquals(12, DebugViewMode.values().length);
        assertEquals(expectedOrder, List.of(DebugViewMode.values()));
    }

    @Test
    void matchesSpecRoutingTable() {
        assertMode(DebugViewMode.OFF, 0, DebugViewMode.BlitBranch.NONE, false, false, false, false);
        assertMode(
                DebugViewMode.SHADED,
                5,
                DebugViewMode.BlitBranch.SHADED_SPLIT,
                true,
                false,
                true,
                true);
        assertMode(
                DebugViewMode.NORMAL_MATERIAL,
                1,
                DebugViewMode.BlitBranch.DEBUG_BLIT,
                false,
                true,
                false,
                true);
        assertMode(
                DebugViewMode.REVERSED_Z_DEPTH,
                2,
                DebugViewMode.BlitBranch.DEBUG_BLIT,
                false,
                true,
                false,
                true);
        assertMode(
                DebugViewMode.TILE_HEATMAP,
                3,
                DebugViewMode.BlitBranch.DEBUG_BLIT,
                false,
                true,
                false,
                false);
        assertMode(
                DebugViewMode.SECTION_BOUNDARY,
                6,
                DebugViewMode.BlitBranch.DEBUG_BLIT,
                false,
                true,
                false,
                true);
        assertMode(
                DebugViewMode.UV_AO,
                7,
                DebugViewMode.BlitBranch.DEBUG_BLIT,
                false,
                true,
                false,
                true);
        assertMode(
                DebugViewMode.HIZ_PYRAMID,
                8,
                DebugViewMode.BlitBranch.DEBUG_BLIT,
                false,
                true,
                false,
                false);
        assertMode(
                DebugViewMode.WIREFRAME,
                9,
                DebugViewMode.BlitBranch.DEBUG_BLIT,
                false,
                true,
                false,
                true);
        assertMode(
                DebugViewMode.TEXTURE_MIP_LOD,
                11,
                DebugViewMode.BlitBranch.DEBUG_BLIT,
                false,
                true,
                false,
                false);
        assertMode(
                DebugViewMode.GEOMETRY_LOD,
                12,
                DebugViewMode.BlitBranch.DEBUG_BLIT,
                false,
                true,
                false,
                false);
        assertMode(
                DebugViewMode.WHITE_AO,
                10,
                DebugViewMode.BlitBranch.SHADED_SPLIT,
                true,
                false,
                true,
                true);
    }

    @Test
    void tileHeatmapLabelMentions32x32() {
        assertTrue(DebugViewMode.TILE_HEATMAP.displayLabel().contains("32x32"));
    }

    @Test
    void cyclesForwardAndBackwardWithWrapAround() {
        DebugViewMode[] modes = DebugViewMode.values();
        DebugViewMode cursor = DebugViewMode.OFF;
        for (DebugViewMode expected : modes) {
            assertEquals(expected, cursor);
            cursor = cursor.next();
        }
        assertEquals(DebugViewMode.OFF, cursor);
        assertEquals(DebugViewMode.WHITE_AO, DebugViewMode.OFF.previous());

        cursor = DebugViewMode.WHITE_AO;
        for (int i = modes.length - 1; i >= 0; i--) {
            assertEquals(modes[i], cursor);
            cursor = cursor.previous();
        }
        assertEquals(DebugViewMode.WHITE_AO, cursor);
    }

    @Test
    void parsesByNameIgnoreCaseAndShaderModeId() {
        assertEquals(Optional.of(DebugViewMode.SHADED), DebugViewMode.fromNameIgnoreCase("shaded"));
        assertEquals(
                Optional.of(DebugViewMode.SECTION_BOUNDARY),
                DebugViewMode.fromNameIgnoreCase("Section_Boundary"));
        assertEquals(
                Optional.of(DebugViewMode.TEXTURE_MIP_LOD),
                DebugViewMode.fromNameIgnoreCase("texture_mip_lod"));
        assertEquals(
                Optional.of(DebugViewMode.GEOMETRY_LOD),
                DebugViewMode.fromNameIgnoreCase("geometry_lod"));
        assertEquals(Optional.empty(), DebugViewMode.fromNameIgnoreCase("PHASE1_OVERLAY"));
        assertEquals(Optional.empty(), DebugViewMode.fromNameIgnoreCase(null));

        assertEquals(Optional.of(DebugViewMode.OFF), DebugViewMode.fromShaderModeId(0));
        assertEquals(Optional.of(DebugViewMode.SHADED), DebugViewMode.fromShaderModeId(5));
        assertEquals(Optional.of(DebugViewMode.WHITE_AO), DebugViewMode.fromShaderModeId(10));
        assertEquals(
                Optional.of(DebugViewMode.TEXTURE_MIP_LOD), DebugViewMode.fromShaderModeId(11));
        assertEquals(Optional.of(DebugViewMode.GEOMETRY_LOD), DebugViewMode.fromShaderModeId(12));
        assertEquals(Optional.empty(), DebugViewMode.fromShaderModeId(4));
        assertEquals(Optional.empty(), DebugViewMode.fromShaderModeId(-1));
    }

    private static void assertMode(
            DebugViewMode mode,
            int expectedShaderModeId,
            DebugViewMode.BlitBranch expectedBranch,
            boolean expectedWritesDepth,
            boolean expectedOverlay,
            boolean expectedAutoSuppress,
            boolean expectedTranslucent) {
        assertEquals(expectedShaderModeId, mode.shaderModeId(), mode.name() + " shaderModeId");
        assertEquals(expectedBranch, mode.blitBranch(), mode.name() + " blitBranch");
        assertEquals(expectedWritesDepth, mode.writesDepth(), mode.name() + " writesDepth");
        assertEquals(expectedOverlay, mode.isOverlay(), mode.name() + " isOverlay");
        assertEquals(
                expectedAutoSuppress,
                mode.autoSuppressesVanilla(),
                mode.name() + " autoSuppressesVanilla");
        assertEquals(
                expectedTranslucent,
                mode.dispatchesTranslucent(),
                mode.name() + " dispatchesTranslucent");
        assertEquals(mode != DebugViewMode.OFF, mode.isEnabled(), mode.name() + " isEnabled");
        assertEquals(
                expectedBranch == DebugViewMode.BlitBranch.SHADED_SPLIT,
                mode.isShaded(),
                mode.name() + " isShaded");
        assertFalse(mode.displayLabel().isBlank(), mode.name() + " displayLabel");
    }
}
