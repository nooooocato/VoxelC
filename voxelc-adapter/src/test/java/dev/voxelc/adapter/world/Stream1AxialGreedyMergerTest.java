package dev.voxelc.adapter.world;

import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.Oct16NormalCodec;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.Stream1QuadList;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class Stream1AxialGreedyMergerTest {

    @Test
    void mergesShell0AndShell1LeavesDespiteDistinctCoherentHashesOnPositiveAndNegativeAxes() {
        CompiledLodTable table = MicroLodGsonLoader.shared().activeTable();
        int shell0 = table.ruleNameToSlot().get("leaves_shell_0");
        int shell1 = table.ruleNameToSlot().get("leaves_shell_1");
        int octUp = Oct16NormalCodec.encodeOct16FromEdges(1f, 0f, 0f, 0f, 0f, 1f);
        int octWest = Oct16NormalCodec.encodeOct16FromEdges(0f, 0f, -1f, 0f, 1f, 0f);

        Stream1QuadList.Builder builder = Stream1QuadList.builder();
        // 4x4 outer leaves Shell 0 (+Y top faces) with per-block coherentHash
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                int meta = GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        false, false, false, false, QuadDirection.UP.dir(),
                        true, false, true, 12);
                int lodMeta = StaticGeneralLodSidecarLayout.packLodMeta(
                        shell0, 0, QuadDirection.UP.dir(),
                        (x * 31 + z * 17) & 0xFF, false, true, true);
                builder.add(new GeneralQuadLayout.GeneralQuad(
                        x, 8f, z, meta,
                        1f, 0f, 0f, 0xFF3FA03F,
                        0f, 0f, 1f, GeneralQuadLayout.packCutoutMaskAndOct16(1, Oct16NormalCodec.octX(octUp), Oct16NormalCodec.octY(octUp)),
                        0.1f, 0.2f, 0.05f, 0f, 0f, 0.05f,
                        0xC0C0C0C0, 0xF0F0F0F0),
                        new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(lodMeta, 0));
            }
        }
        // 4x4 LOD leaves Shell 1 (-X west faces with negative edgeU = (0, 0, -1))
        for (int y = 0; y < 4; y++) {
            for (int z = 1; z <= 4; z++) {
                int meta = GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        false, false, false, false, QuadDirection.WEST.dir(),
                        true, false, true, 12);
                int lodMeta = StaticGeneralLodSidecarLayout.packLodMeta(
                        shell1, 0, QuadDirection.WEST.dir(),
                        (y * 13 + z * 7) & 0xFF, false, true, false);
                builder.add(new GeneralQuadLayout.GeneralQuad(
                        3f, y, z, meta,
                        0f, 0f, -1f, 0xFF3FA03F,
                        0f, 1f, 0f, GeneralQuadLayout.packCutoutMaskAndOct16(1, Oct16NormalCodec.octX(octWest), Oct16NormalCodec.octY(octWest)),
                        0.1f, 0.2f, 0.05f, 0f, 0f, 0.05f,
                        0xB0B0B0B0, 0xF0F0F0F0),
                        new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(lodMeta, 0));
            }
        }

        Stream1QuadList merged = Stream1AxialGreedyMerger.merge(builder.build(), table);
        assertEquals(2, merged.size(), "Expected 16+16 leaf faces to merge into 2 quads");

        for (int i = 0; i < merged.size(); i++) {
            GeneralQuadLayout.GeneralQuad q = merged.quad(i);
            StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar s = merged.sidecar(i);
            assertEquals(4, StaticGeneralLodSidecarLayout.greedySpanU(s.lodMeta()));
            assertEquals(4, StaticGeneralLodSidecarLayout.greedySpanV(s.lodMeta()));
            if (q.edgeUZ() < 0f) {
                assertEquals(4f, q.originZ(), 1e-4f, "Negative-axis anchor should sit at gu + w = 4");
                assertEquals(-4f, q.edgeUZ(), 1e-4f);
                assertEquals(4f, q.edgeVY(), 1e-4f);
            } else {
                assertEquals(4f, q.edgeUX(), 1e-4f);
                assertEquals(4f, q.edgeVZ(), 1e-4f);
            }
        }
    }

    @Test
    void mergesProtectedTranslucentGlassAndEnablesLodSidecarFlag() {
        CompiledLodTable table = MicroLodGsonLoader.shared().activeTable();
        Stream1QuadList.Builder builder = Stream1QuadList.builder();
        int meta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_TRANSLUCENT, GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                false, false, false, false, QuadDirection.UP.dir(),
                false, false, false, 20);
        for (int z = 0; z < 2; z++) {
            for (int x = 0; x < 3; x++) {
                builder.add(new GeneralQuadLayout.GeneralQuad(
                        x, 5f, z, meta,
                        1f, 0f, 0f, 0xFFFFFFFF,
                        0f, 0f, 1f, 0,
                        0.0f, 0.0f, 0.1f, 0f, 0f, 0.1f,
                        0, 0),
                        StaticGeneralLodSidecarLayout.EMPTY);
            }
        }

        Stream1QuadList merged = Stream1AxialGreedyMerger.merge(builder.build(), table);
        assertEquals(1, merged.size());
        assertTrue(GeneralQuadLayout.hasLodSidecar(merged.quad(0).packedMeta()),
                "Merged glass must set hasLodSidecar=true so GPU reads greedySpan");
        assertEquals(0, StaticGeneralLodSidecarLayout.lodProfileId(merged.sidecar(0).lodMeta()));
        assertEquals(3, StaticGeneralLodSidecarLayout.greedySpanU(merged.sidecar(0).lodMeta()));
        assertEquals(2, StaticGeneralLodSidecarLayout.greedySpanV(merged.sidecar(0).lodMeta()));
    }

    @Test
    void skipsNonUniformBakedAoFarCullAndFluidQuads() {
        CompiledLodTable table = MicroLodGsonLoader.shared().activeTable();
        int plantSlot = table.ruleNameToSlot().get("cross_plant");
        Stream1QuadList.Builder builder = Stream1QuadList.builder();

        // 1. Non-uniform baked AO leaves (2 adjacent quads) -> must not merge
        int leafMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, QuadDirection.UP.dir(),
                true, false, true, 12);
        int leafLodMeta = StaticGeneralLodSidecarLayout.packLodMeta(
                table.ruleNameToSlot().get("leaves_shell_0"), 0, QuadDirection.UP.dir(),
                0, false, true, true);
        for (int x = 0; x < 2; x++) {
            builder.add(new GeneralQuadLayout.GeneralQuad(
                    x, 4f, 0f, leafMeta,
                    1f, 0f, 0f, 0xFFFFFFFF,
                    0f, 0f, 1f, 0,
                    0f, 0f, 0.1f, 0f, 0f, 0.1f,
                    0xFFC0C0FF, 0xF0F0F0F0),
                    new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(leafLodMeta, 0));
        }

        // 2. Far-cull / plane-collapse profile quads -> must not merge
        int plantLodMeta = StaticGeneralLodSidecarLayout.packLodMeta(
                plantSlot, 0, QuadDirection.NORTH.dir(), 0, false, false, false);
        for (int x = 0; x < 2; x++) {
            builder.add(new GeneralQuadLayout.GeneralQuad(
                    x, 1f, 2f, leafMeta,
                    1f, 0f, 0f, 0xFFFFFFFF,
                    0f, 1f, 0f, 0,
                    0f, 0f, 0.1f, 0f, 0f, 0.1f,
                    0xFFFFFFFF, 0xF0F0F0F0),
                    new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(plantLodMeta, 0));
        }

        // 3. Fluid quad (disableDirShade=true) -> must pass through untouched
        int fluidMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_TRANSLUCENT, GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                true, false, true, true, GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                false, false, false, 0);
        builder.add(new GeneralQuadLayout.GeneralQuad(
                0f, 0.888f, 0f, fluidMeta,
                1f, 0f, 0f, 0xFF3F76E4,
                0f, 0f, 1f, GeneralQuadLayout.TRANSLUCENT_NO_ZERO_ALPHA_TAG,
                0f, 0f, 0.1f, 0f, 0f, 0.1f,
                0, 0),
                StaticGeneralLodSidecarLayout.EMPTY);

        Stream1QuadList merged = Stream1AxialGreedyMerger.merge(builder.build(), table);
        assertEquals(5, merged.size());
        for (int i = 0; i < merged.size(); i++) {
            assertEquals(1, StaticGeneralLodSidecarLayout.greedySpanU(merged.sidecar(i).lodMeta()));
            assertEquals(1, StaticGeneralLodSidecarLayout.greedySpanV(merged.sidecar(i).lodMeta()));
        }
        assertFalse(GeneralQuadLayout.hasLodSidecar(merged.quad(4).packedMeta()));
    }
}
