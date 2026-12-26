package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class FluidQuadGreedyMergerTest {

    @Test
    void mergesFull16x16FlatWaterPlaneIntoSingleTiledQuad() {
        int meta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        false,
                        false,
                        true, // useSmoothLightGrid (non-emissive fluid)
                        true,
                        GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                        false,
                        0);
        List<GeneralQuadLayout.GeneralQuad> quads = new ArrayList<>(256);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                quads.add(
                        new GeneralQuadLayout.GeneralQuad(
                                x,
                                0.8888f,
                                z,
                                meta,
                                0.0f,
                                0.0f,
                                1.0f,
                                0xFFCC8833,
                                1.0f,
                                0.0f,
                                0.0f,
                                0x00808000,
                                0.25f,
                                0.50f,
                                0.0f,
                                0.0625f,
                                0.0625f,
                                0.0f,
                                0,
                                0));
            }
        }

        int eliminated = FluidQuadGreedyMerger.mergeInPlace(quads);
        assertEquals(255, eliminated);
        assertEquals(1, quads.size());

        GeneralQuadLayout.GeneralQuad merged = quads.getFirst();
        assertEquals(0.0f, merged.originX(), 1e-5f);
        assertEquals(0.8888f, merged.originY(), 1e-5f);
        assertEquals(0.0f, merged.originZ(), 1e-5f);
        assertEquals(0.0f, merged.edgeUX(), 1e-5f);
        assertEquals(16.0f, merged.edgeUZ(), 1e-5f);
        assertEquals(16.0f, merged.edgeVX(), 1e-5f);
        assertEquals(0.0f, merged.edgeVZ(), 1e-5f);
        assertEquals(16 | (16 << 8), merged.bakedShadeOrAux());
    }

    @Test
    void preservesSlopedFlowingWaterAndDistinctBiomeColors() {
        int meta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        false,
                        false,
                        true,
                        true,
                        GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                        false,
                        0);
        List<GeneralQuadLayout.GeneralQuad> quads = new ArrayList<>();
        // Sloped quad (edgeUY != 0) must not be merged.
        quads.add(
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        0.8f,
                        0f,
                        meta,
                        1f,
                        -0.1f,
                        0f,
                        0xFFCC8833,
                        0f,
                        0f,
                        1f,
                        0,
                        0f,
                        0f,
                        0.1f,
                        0f,
                        0f,
                        0.1f,
                        0,
                        0));
        // Two flat quads with different biome tint colors must stay separate.
        quads.add(
                new GeneralQuadLayout.GeneralQuad(
                        2f,
                        0.88f,
                        0f,
                        meta,
                        1f,
                        0f,
                        0f,
                        0xFF112233,
                        0f,
                        0f,
                        1f,
                        0,
                        0f,
                        0f,
                        0.1f,
                        0f,
                        0f,
                        0.1f,
                        0,
                        0));
        quads.add(
                new GeneralQuadLayout.GeneralQuad(
                        3f,
                        0.88f,
                        0f,
                        meta,
                        1f,
                        0f,
                        0f,
                        0xFF445566,
                        0f,
                        0f,
                        1f,
                        0,
                        0f,
                        0f,
                        0.1f,
                        0f,
                        0f,
                        0.1f,
                        0,
                        0));

        int eliminated = FluidQuadGreedyMerger.mergeInPlace(quads);
        assertEquals(0, eliminated);
        assertEquals(3, quads.size());
    }
}
