package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.lod.MicroLodConfig;
import dev.voxelc.core.lod.MicroLodConfigParser;
import dev.voxelc.core.meshing.VoxelCoords;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for Phase 7 V2 pure physical classifiers:
 * {@code #} crop grid detection, clear/stained glass shells, X/Y/Z 1D chain run detector
 * (with automatic break on normal/UV/color mismatch), and {@link MicroLodConfig} blacklists.
 */
final class MicroLodV2ClassifierTest {

    @Test
    void detectsCropHashGridPhysicallyFromFourInteriorVerticalPlanes() {
        List<SubchunkExtractor.StaticModelQuad> cropQuads = List.of(
                // 2 X-normal vertical planes at x = 4.25 and x = 4.75
                verticalPlaneX(4.25f, 5f, 6f),
                verticalPlaneX(4.75f, 5f, 6f),
                // 2 Z-normal vertical planes at z = 6.25 and z = 6.75
                verticalPlaneZ(4f, 5f, 6.25f),
                verticalPlaneZ(4f, 5f, 6.75f)
        );
        assertTrue(PhysicalCutoutLodClassifier.isCropGridCell(cropQuads, 4, 5, 6),
                "4 interior vertical X+Z planes must be detected as a # crop grid");

        // Diagonal cross plant must NOT be classified as a # crop grid
        List<SubchunkExtractor.StaticModelQuad> crossQuads = List.of(
                new SubchunkExtractor.StaticModelQuad(
                        4.15f, 5f, 6.15f, 4.85f, 5f, 6.85f, 4.15f, 6f, 6.15f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, null,
                        0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0)
        );
        assertEquals(false, PhysicalCutoutLodClassifier.isCropGridCell(crossQuads, 4, 5, 6));
    }

    @Test
    void detectsHorizontalXAndZ1dChainsAndBreaksAutomaticallyOnColorOrUvMismatch() {
        // 4 straight flat rails/redstone along +X (x = 2..5, y = 4.0625, z = 7),
        // with x=2,3,4 having power color 0xFF0000FF and x=5 having a different power color 0xFF000080.
        List<GeneralQuadLayout.GeneralQuad> quads = new ArrayList<>();
        quads.add(horizontalTrackQuad(2f, 4.0625f, 7f, 0xFF0000FF, 0.0f));
        quads.add(horizontalTrackQuad(3f, 4.0625f, 7f, 0xFF0000FF, 0.0f));
        quads.add(horizontalTrackQuad(4f, 4.0625f, 7f, 0xFF0000FF, 0.0f));
        quads.add(horizontalTrackQuad(5f, 4.0625f, 7f, 0xFF000080, 0.0f)); // color break!

        // 3 straight flat rails along +Z (x = 10, y = 4.0625, z = 1..3), with z=3 having different UV (curve!)
        quads.add(horizontalTrackQuad(10f, 4.0625f, 1f, 0xFFFFFFFF, 0.25f));
        quads.add(horizontalTrackQuad(10f, 4.0625f, 2f, 0xFFFFFFFF, 0.25f));
        quads.add(horizontalTrackQuad(10f, 4.0625f, 3f, 0xFFFFFFFF, 0.50f)); // UV break!

        Chain1dRunDetector.detectAndTagHorizontalChains(quads);

        // X run: indices 0,1,2 form a length-3 X-chain; index 3 stays single/untagged (OVERLAY)
        for (int i = 0; i < 3; i++) {
            GeneralQuadLayout.GeneralQuad q = quads.get(i);
            assertEquals(GeneralQuadLayout.CUTOUT_LOD_VINE, GeneralQuadLayout.lodProfileId(q.packedMeta()));
            assertEquals(GeneralQuadLayout.CHAIN_AXIS_X, GeneralQuadLayout.chain1dAxis(q.packedLight()));
            assertEquals(i, GeneralQuadLayout.chain1dRank(q.packedLight()));
            assertEquals(2 - i, GeneralQuadLayout.chain1dRemaining(q.packedLight()));
        }
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_OVERLAY,
                GeneralQuadLayout.lodProfileId(quads.get(3).packedMeta()),
                "Redstone quad with different power color must break the 1D chain");

        // Z run: indices 4,5 form a length-2 Z-chain; index 6 (different UV curve) breaks the chain
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_VINE, GeneralQuadLayout.lodProfileId(quads.get(4).packedMeta()));
        assertEquals(GeneralQuadLayout.CHAIN_AXIS_Z, GeneralQuadLayout.chain1dAxis(quads.get(4).packedLight()));
        assertEquals(0, GeneralQuadLayout.chain1dRank(quads.get(4).packedLight()));
        assertEquals(1, GeneralQuadLayout.chain1dRemaining(quads.get(4).packedLight()));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_OVERLAY,
                GeneralQuadLayout.lodProfileId(quads.get(6).packedMeta()),
                "Curved rail with different UV must break the 1D chain");
    }

    @Test
    void classifiesGlassShellsAndRespectsMicroLodConfigBlacklists() {
        MicroLodConfig config = MicroLodConfig.defaults().merge(MicroLodConfigParser.parseOverlay("""
                {
                  "disabledBlocks": ["minecraft:tinted_glass"],
                  "profiles": {
                    "stained_glass_outer": {
                      "excludeBlocks": ["minecraft:black_stained_glass"]
                    }
                  }
                }
                """));

        assertEquals(GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER,
                config.resolveProfileId("minecraft:red_stained_glass", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                config.resolveProfileId("minecraft:tinted_glass", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                config.resolveProfileId("minecraft:black_stained_glass", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER));
    }

    @Test
    void breaksHorizontal1dChainWhenBlockStateHashDiffersEvenWithIdenticalUvAndColor() {
        List<GeneralQuadLayout.GeneralQuad> quads = new ArrayList<>();
        quads.add(horizontalTrackQuad(2f, 4.0625f, 7f, 0xFFFFFFFF, 0.0f));
        quads.add(horizontalTrackQuad(3f, 4.0625f, 7f, 0xFFFFFFFF, 0.0f));
        quads.add(horizontalTrackQuad(4f, 4.0625f, 7f, 0xFFFFFFFF, 0.0f));
        // Quad 2 has a different BlockState identity hash (e.g. powered=true vs powered=false)
        int[] stateHashes = new int[]{101, 101, 202};

        Chain1dRunDetector.detectAndTagHorizontalChains(quads, stateHashes);

        assertEquals(GeneralQuadLayout.CUTOUT_LOD_VINE, GeneralQuadLayout.lodProfileId(quads.get(0).packedMeta()));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_VINE, GeneralQuadLayout.lodProfileId(quads.get(1).packedMeta()));
        assertEquals(1, GeneralQuadLayout.chain1dRemaining(quads.get(0).packedLight()));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_OVERLAY, GeneralQuadLayout.lodProfileId(quads.get(2).packedMeta()),
                "Different BlockState hash must prevent merging across state boundaries");
    }

    @Test
    void detectsCrossPlantEmissiveMultiPlaneFireAndInteriorGlassShells() {
        // Cross plant (sugar cane / weeping vine) has diagonal vertical cutout planes
        List<SubchunkExtractor.StaticModelQuad> crossPlant = List.of(
                new SubchunkExtractor.StaticModelQuad(
                        4.15f, 5f, 6.15f, 4.85f, 5f, 6.85f, 4.15f, 6f, 6.15f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, null,
                        0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0),
                new SubchunkExtractor.StaticModelQuad(
                        4.15f, 5f, 6.85f, 4.85f, 5f, 6.15f, 4.15f, 6f, 6.85f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, null,
                        0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0)
        );
        assertTrue(PhysicalCutoutLodClassifier.isCrossPlantCell(crossPlant));

        // Fire: >= 3 large emissive cutout quads
        List<SubchunkExtractor.StaticModelQuad> fireQuads = List.of(
                emissiveCutoutQuad(4f, 5f, 6f, 1f, 1f),
                emissiveCutoutQuad(4f, 5f, 6.9f, 1f, 1f),
                emissiveCutoutQuad(4.5f, 5f, 6f, 1f, 1f)
        );
        assertTrue(PhysicalCutoutLodClassifier.isEmissiveMultiPlaneCell(fireQuads),
                "Fire with >= 3 large emissive cutout planes must match emissive_multiplane");

        // Tiny torch: emissive quads have area << 0.45 -> must stay protected
        List<SubchunkExtractor.StaticModelQuad> torchQuads = List.of(
                emissiveCutoutQuad(4.4f, 5f, 6.4f, 0.125f, 0.5f),
                emissiveCutoutQuad(4.4f, 5f, 6.5f, 0.125f, 0.5f),
                emissiveCutoutQuad(4.5f, 5f, 6.4f, 0.125f, 0.5f)
        );
        assertFalse(PhysicalCutoutLodClassifier.isEmissiveMultiPlaneCell(torchQuads),
                "Small torch planes must NOT match emissive_multiplane");

        // Interior glass shell: surrounded on all 6 faces by glass/solid -> interior; expose 1 face -> outer
        boolean[] glassFullCube = new boolean[VoxelCoords.PADDED_VOLUME];
        boolean[] solidOpaque = new boolean[VoxelCoords.PADDED_VOLUME];
        glassFullCube[VoxelCoords.paddedIndex(5, 5, 5)] = true;
        glassFullCube[VoxelCoords.paddedIndex(6, 5, 5)] = true;
        glassFullCube[VoxelCoords.paddedIndex(4, 5, 5)] = true;
        glassFullCube[VoxelCoords.paddedIndex(5, 6, 5)] = true;
        glassFullCube[VoxelCoords.paddedIndex(5, 4, 5)] = true;
        glassFullCube[VoxelCoords.paddedIndex(5, 5, 6)] = true;
        solidOpaque[VoxelCoords.paddedIndex(5, 5, 4)] = true;
        assertTrue(PhysicalCutoutLodClassifier.isInteriorGlassCell(5, 5, 5, glassFullCube, solidOpaque));

        // Interior glass shell: >= 4 enclosed neighbors -> interior; <= 3 -> outer shell
        solidOpaque[VoxelCoords.paddedIndex(5, 5, 4)] = false;
        glassFullCube[VoxelCoords.paddedIndex(5, 5, 6)] = false;
        glassFullCube[VoxelCoords.paddedIndex(5, 6, 5)] = false;
        assertFalse(PhysicalCutoutLodClassifier.isInteriorGlassCell(5, 5, 5, glassFullCube, solidOpaque));
    }

    @Test
    void tagsWaterFluidsWithFluidWaterProfileWhileLeavingLavaProtected() {
        List<GeneralQuadLayout.GeneralQuad> waterOut = new ArrayList<>();
        FluidQuadExtractor.extractCell(
                (x, y, z) -> (x == 2 && y == 3 && z == 4)
                        ? new FluidQuadExtractor.FluidCell(FluidQuadExtractor.FluidKind.WATER, 0.875f, false, 0xFF3F76E4)
                        : FluidQuadExtractor.FluidCell.EMPTY,
                (x, y, z, d) -> d == QuadDirection.UP,
                2, 3, 4, 0f, 0f, 0.1f, 0.1f, waterOut, 16);
        assertEquals(1, waterOut.size());
        assertEquals(GeneralQuadLayout.LOD_PROFILE_FLUID_WATER,
                GeneralQuadLayout.lodProfileId(waterOut.get(0).packedMeta()));

        List<GeneralQuadLayout.GeneralQuad> lavaOut = new ArrayList<>();
        FluidQuadExtractor.extractCell(
                (x, y, z) -> (x == 2 && y == 3 && z == 4)
                        ? new FluidQuadExtractor.FluidCell(FluidQuadExtractor.FluidKind.LAVA, 0.875f, false, 0xFFFFFFFF)
                        : FluidQuadExtractor.FluidCell.EMPTY,
                (x, y, z, d) -> d == QuadDirection.UP,
                2, 3, 4, 0f, 0f, 0.1f, 0.1f, lavaOut, 16);
        assertEquals(1, lavaOut.size());
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                GeneralQuadLayout.lodProfileId(lavaOut.get(0).packedMeta()));
    }

    private static SubchunkExtractor.StaticModelQuad emissiveCutoutQuad(
            float x, float y, float z, float w, float h) {
        return new SubchunkExtractor.StaticModelQuad(
                x, y, z, x + w, y, z, x, y + h, z,
                GeneralQuadLayout.LAYER_CUTOUT, true, QuadDirection.SOUTH,
                0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0);
    }

    private static SubchunkExtractor.StaticModelQuad verticalPlaneX(float x, float y, float z) {
        return new SubchunkExtractor.StaticModelQuad(
                x, y, z, x, y + 1f, z, x, y, z + 1f,
                GeneralQuadLayout.LAYER_CUTOUT, false, null,
                0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0);
    }

    private static SubchunkExtractor.StaticModelQuad verticalPlaneZ(float x, float y, float z) {
        return new SubchunkExtractor.StaticModelQuad(
                x, y, z, x + 1f, y, z, x, y + 1f, z,
                GeneralQuadLayout.LAYER_CUTOUT, false, null,
                0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0);
    }

    private static GeneralQuadLayout.GeneralQuad horizontalTrackQuad(
            float x, float y, float z, int packedColor, float uvU0) {
        int meta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, QuadDirection.UP.dir(), false,
                GeneralQuadLayout.CUTOUT_LOD_OVERLAY, 0);
        return new GeneralQuadLayout.GeneralQuad(
                x, y, z, meta,
                1f, 0f, 0f, packedColor,
                0f, 0f, 1f, GeneralQuadLayout.packCutoutMaskAndOct16(5, 128, 128),
                uvU0, 0f, 0.0625f, 0f, 0f, 0.0625f,
                0xFFFFFFFF, 0xF0F0F0F0);
    }
}
