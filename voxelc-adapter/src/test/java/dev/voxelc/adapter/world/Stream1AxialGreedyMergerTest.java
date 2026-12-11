package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.lod.Stream1QuadList;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class Stream1AxialGreedyMergerTest {

    @Test
    void mergesCoplanarTranslucentGlassAndEncodesTileSpanWithoutSidecars() {
        Stream1QuadList.Builder builder = Stream1QuadList.builder();
        int meta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_TRANSLUCENT, GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                false, false, false, false, QuadDirection.UP.dir(),
                false, false, 20);
        for (int z = 0; z < 2; z++) {
            for (int x = 0; x < 3; x++) {
                builder.add(new GeneralQuadLayout.GeneralQuad(
                        x, 5f, z, meta,
                        1f, 0f, 0f, 0xFFFFFFFF,
                        0f, 0f, 1f, 0,
                        0.0f, 0.0f, 0.1f, 0f, 0f, 0.1f,
                        0, 0));
            }
        }

        Stream1QuadList merged = Stream1AxialGreedyMerger.merge(builder.build());
        assertEquals(1, merged.size());
        assertEquals(3, merged.quad(0).bakedShadeOrAux() & 0xFF);
        assertEquals(2, (merged.quad(0).bakedShadeOrAux() >>> 8) & 0xFF);
    }

    @Test
    void mergesNegativeAxisNonBakedCutoutQuads() {
        Stream1QuadList.Builder builder = Stream1QuadList.builder();
        int westMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, QuadDirection.WEST.dir(),
                false, false, 12);
        for (int y = 0; y < 4; y++) {
            for (int z = 1; z <= 4; z++) {
                builder.add(new GeneralQuadLayout.GeneralQuad(
                        3f, y, z, westMeta,
                        0f, 0f, -1f, 0xFF3FA03F,
                        0f, 1f, 0f, 0,
                        0.1f, 0.2f, 0.05f, 0f, 0f, 0.05f,
                        0, 0));
            }
        }

        Stream1QuadList merged = Stream1AxialGreedyMerger.merge(builder.build());
        assertEquals(1, merged.size());
        assertEquals(4f, merged.quad(0).originZ(), 1e-4f);
        assertEquals(-4f, merged.quad(0).edgeUZ(), 1e-4f);
        assertEquals(4f, merged.quad(0).edgeVY(), 1e-4f);
        assertEquals(4, merged.quad(0).bakedShadeOrAux() & 0xFF);
        assertEquals(4, (merged.quad(0).bakedShadeOrAux() >>> 8) & 0xFF);
    }

    @Test
    void skipsBakedAoShell1LatticeEmissiveAndFluidQuads() {
        Stream1QuadList.Builder builder = Stream1QuadList.builder();

        // 1. Baked AO leaves (hasBakedVertexLight) -> must not merge
        int bakedMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, QuadDirection.UP.dir(),
                true, false, 12);
        for (int x = 0; x < 2; x++) {
            builder.add(new GeneralQuadLayout.GeneralQuad(
                    x, 4f, 0f, bakedMeta,
                    1f, 0f, 0f, 0xFFFFFFFF,
                    0f, 0f, 1f, 0,
                    0f, 0f, 0.1f, 0f, 0f, 0.1f,
                    0xFFC0C0FF, 0xF0F0F0F0));
        }

        // 2. Shell 1 porosity AO or structural lattice -> must not merge
        int latticeMeta = GeneralQuadLayout.withStructuralLattice(
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        false, false, false, false, QuadDirection.NORTH.dir(),
                        false, false, 12),
                true);
        for (int x = 0; x < 2; x++) {
            builder.add(new GeneralQuadLayout.GeneralQuad(
                    x, 1f, 2f, latticeMeta,
                    1f, 0f, 0f, 0xFFFFFFFF,
                    0f, 1f, 0f, 0,
                    0f, 0f, 0.1f, 0f, 0f, 0.1f,
                    0, 0));
        }

        // 3. Fluid quad (disableDirShade=true) -> must pass through untouched
        int fluidMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_TRANSLUCENT, GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                true, false, true, true, GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                false, false, 0);
        builder.add(new GeneralQuadLayout.GeneralQuad(
                0f, 0.888f, 0f, fluidMeta,
                1f, 0f, 0f, 0xFF3F76E4,
                0f, 0f, 1f, GeneralQuadLayout.TRANSLUCENT_NO_ZERO_ALPHA_TAG,
                0f, 0f, 0.1f, 0f, 0f, 0.1f,
                0, 0));

        Stream1QuadList merged = Stream1AxialGreedyMerger.merge(builder.build());
        assertEquals(5, merged.size());
    }
}
