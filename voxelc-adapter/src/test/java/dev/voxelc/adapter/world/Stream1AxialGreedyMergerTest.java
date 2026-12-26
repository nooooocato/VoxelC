package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.voxelc.lod.Stream1QuadList;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import org.junit.jupiter.api.Test;

final class Stream1AxialGreedyMergerTest {

    @Test
    void mergesCoplanarTranslucentGlassAndEncodesTileSpanWithoutSidecars() {
        Stream1QuadList.Builder builder = Stream1QuadList.builder();
        int meta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        false,
                        false,
                        false,
                        false,
                        QuadDirection.UP.dir(),
                        false,
                        false,
                        20);
        for (int z = 0; z < 2; z++) {
            for (int x = 0; x < 3; x++) {
                builder.add(
                        new GeneralQuadLayout.GeneralQuad(
                                x,
                                5f,
                                z,
                                meta,
                                1f,
                                0f,
                                0f,
                                0xFFFFFFFF,
                                0f,
                                0f,
                                1f,
                                0,
                                0.0f,
                                0.0f,
                                0.1f,
                                0f,
                                0f,
                                0.1f,
                                0,
                                0));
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
        int westMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_CUTOUT,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        false,
                        false,
                        false,
                        false,
                        QuadDirection.WEST.dir(),
                        false,
                        false,
                        12);
        for (int y = 0; y < 4; y++) {
            for (int z = 1; z <= 4; z++) {
                builder.add(
                        new GeneralQuadLayout.GeneralQuad(
                                3f,
                                y,
                                z,
                                westMeta,
                                0f,
                                0f,
                                -1f,
                                0xFF3FA03F,
                                0f,
                                1f,
                                0f,
                                0,
                                0.1f,
                                0.2f,
                                0.05f,
                                0f,
                                0f,
                                0.05f,
                                0,
                                0));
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
        int bakedMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_CUTOUT,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        false,
                        false,
                        false,
                        false,
                        QuadDirection.UP.dir(),
                        true,
                        false,
                        12);
        for (int x = 0; x < 2; x++) {
            builder.add(
                    new GeneralQuadLayout.GeneralQuad(
                            x,
                            4f,
                            0f,
                            bakedMeta,
                            1f,
                            0f,
                            0f,
                            0xFFFFFFFF,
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
                            0xFFC0C0FF,
                            0xF0F0F0F0));
        }

        // 2. Shell 1 porosity AO or structural lattice -> must not merge
        int latticeMeta =
                GeneralQuadLayout.withStructuralLattice(
                        GeneralQuadLayout.packMeta(
                                GeneralQuadLayout.LAYER_CUTOUT,
                                GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                                false,
                                false,
                                false,
                                false,
                                QuadDirection.NORTH.dir(),
                                false,
                                false,
                                12),
                        true);
        for (int x = 0; x < 2; x++) {
            builder.add(
                    new GeneralQuadLayout.GeneralQuad(
                            x,
                            1f,
                            2f,
                            latticeMeta,
                            1f,
                            0f,
                            0f,
                            0xFFFFFFFF,
                            0f,
                            1f,
                            0f,
                            0,
                            0f,
                            0f,
                            0.1f,
                            0f,
                            0f,
                            0.1f,
                            0,
                            0));
        }

        // 3. Fluid quad (disableDirShade=true) -> must pass through untouched
        int fluidMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        true,
                        false,
                        true,
                        true,
                        GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                        false,
                        false,
                        0);
        builder.add(
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        0.888f,
                        0f,
                        fluidMeta,
                        1f,
                        0f,
                        0f,
                        0xFF3F76E4,
                        0f,
                        0f,
                        1f,
                        GeneralQuadLayout.TRANSLUCENT_NO_ZERO_ALPHA_TAG,
                        0f,
                        0f,
                        0.1f,
                        0f,
                        0f,
                        0.1f,
                        0,
                        0));

        Stream1QuadList merged = Stream1AxialGreedyMerger.merge(builder.build());
        assertEquals(5, merged.size());
    }

    @Test
    void mergesUniformBakedTierAShell0AndShell1LeavesWith4x4CapWhilePreservingAoDarkenedShell0() {
        Stream1QuadList.Builder builder = Stream1QuadList.builder();

        // 1) 6x4 flat roof of unoccluded Tier-A Shell-0 leaves (UP dirShade=0xFF, varied sky light)
        // -> 2 quads (4x4 + 2x4)
        int shell0Meta =
                GeneralQuadLayout.withShell0Canopy(
                        GeneralQuadLayout.packMeta(
                                GeneralQuadLayout.LAYER_CUTOUT,
                                GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                                false,
                                false,
                                false,
                                false,
                                QuadDirection.UP.dir(),
                                true,
                                false,
                                15),
                        true);
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 6; x++) {
                int variedLight =
                        GeneralQuadLayout.packBakedVertexLight(
                                0, 15 - (x & 3), 0, 15, 0, 15, 0, 15);
                builder.add(
                        new GeneralQuadLayout.GeneralQuad(
                                x,
                                8f,
                                z,
                                shell0Meta,
                                1f,
                                0f,
                                0f,
                                0xFF3FA03F,
                                0f,
                                0f,
                                1f,
                                0x80800001,
                                0f,
                                0f,
                                1f,
                                0f,
                                0f,
                                1f,
                                0xFFFFFFFF,
                                variedLight));
            }
        }

        // 2) 3x3 interior Shell-1 opaque backplate wall (uniform AO-darkened shade) -> 1 merged
        // quad (3x3)
        int shell1Meta =
                GeneralQuadLayout.withShellPorosityAo(
                        GeneralQuadLayout.packMeta(
                                GeneralQuadLayout.LAYER_OPAQUE,
                                GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                                false,
                                false,
                                false,
                                false,
                                QuadDirection.EAST.dir(),
                                true,
                                false,
                                15),
                        true);
        int shell1Color = 0xAA3FA03F; // finite dSurv = 0xAA in [31:24]
        for (int y = 2; y < 5; y++) {
            for (int z = 2; z < 5; z++) {
                int shade = (y == 2) ? 0x60606060 : 0x70707070;
                builder.add(
                        new GeneralQuadLayout.GeneralQuad(
                                5f,
                                y,
                                z,
                                shell1Meta,
                                0f,
                                0f,
                                1f,
                                shell1Color,
                                0f,
                                1f,
                                0f,
                                0x80800001,
                                0f,
                                0f,
                                1f,
                                0f,
                                0f,
                                1f,
                                shade,
                                0xA0A0A0A0));
            }
        }

        // 3) 2x1 uniformly AO-darkened Shell-0 UP leaves (0x80808080 != 0xFF UP dirShade) -> must
        // NOT merge/brighten
        for (int x = 10; x < 12; x++) {
            builder.add(
                    new GeneralQuadLayout.GeneralQuad(
                            x,
                            4f,
                            10f,
                            shell0Meta,
                            1f,
                            0f,
                            0f,
                            0xFF3FA03F,
                            0f,
                            0f,
                            1f,
                            0x80800001,
                            0f,
                            0f,
                            1f,
                            0f,
                            0f,
                            1f,
                            0x80808080,
                            0x80808080));
        }

        Stream1QuadList merged = Stream1AxialGreedyMerger.merge(builder.build());
        // 24 Shell-0 -> 2 (4x4 + 2x4), 9 Shell-1 -> 1 (3x3), 2 AO-darkened Shell-0 -> 2 untouched =
        // 5 quads!
        assertEquals(5, merged.size());
        long mergedShell0 =
                merged.quads().stream()
                        .filter(q ->
                                GeneralQuadLayout.isShell0Canopy(q.packedMeta())
                                        && !GeneralQuadLayout.hasBakedVertexLight(q.packedMeta())
                                        && GeneralQuadLayout.useSmoothLightGrid(q.packedMeta()))
                        .count();
        long mergedShell1 =
                merged.quads().stream()
                        .filter(q ->
                                GeneralQuadLayout.isShell1Backplate(q.packedMeta())
                                        && !GeneralQuadLayout.hasBakedVertexLight(q.packedMeta())
                                        && GeneralQuadLayout.useSmoothLightGrid(q.packedMeta())
                                        && q.packedColor() == shell1Color)
                        .count();
        assertEquals(
                2L,
                mergedShell0,
                "6x4 Shell-0 roof must split into 2 <=4x4 smooth-LightGrid tiles");
        assertEquals(
                1L,
                mergedShell1,
                "3x3 Shell-1 wall must merge into 1 opaque smooth-LightGrid backplate preserving dSurv");
    }
}
