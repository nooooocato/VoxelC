package dev.voxelc.adapter.world;

import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.lod.QuadLodBaker;
import dev.voxelc.core.meshing.VoxelCoords;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for V3 physical classifiers wired through {@link CompiledLodTable},
 * {@link QuadLodBaker}, and {@link FluidQuadExtractor}: {@code #} crop grid detection,
 * clear/stained glass shells, X/Y/Z 1D chain run baking (with automatic break on
 * normal/UV/color/{@code BlockState} mismatch and half-cell protection), and fluid tagging.
 */
final class MicroLodV2ClassifierTest {

    @Test
    void detectsCropHashGridAndCrossAndFireFromBakedQuadFallback() {
        List<QuadLodBaker.InputQuad> cropQuads = List.of(
                verticalPlaneX(4.25f, 5f, 6f).toBakerInput(),
                verticalPlaneX(4.75f, 5f, 6f).toBakerInput(),
                verticalPlaneZ(4f, 5f, 6.25f).toBakerInput(),
                verticalPlaneZ(4f, 5f, 6.75f).toBakerInput()
        );
        assertEquals(ModelPrototype.CROP_GRID,
                QuadLodBaker.inferBakedFallbackPrototype(cropQuads, 4, 5, 6, false, false, false));

        List<QuadLodBaker.InputQuad> crossQuads = List.of(
                new SubchunkExtractor.StaticModelQuad(
                        4.15f, 5f, 6.15f, 4.85f, 5f, 6.85f, 4.15f, 6f, 6.15f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, null,
                        0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0).toBakerInput()
        );
        assertEquals(ModelPrototype.CROSS,
                QuadLodBaker.inferBakedFallbackPrototype(crossQuads, 4, 5, 6, false, false, false));

        List<QuadLodBaker.InputQuad> fireQuads = List.of(
                emissiveCutoutQuad(4f, 5f, 6f, 1f, 1f).toBakerInput(),
                emissiveCutoutQuad(4f, 5f, 6.9f, 1f, 1f).toBakerInput(),
                emissiveCutoutQuad(4.5f, 5f, 6f, 1f, 1f).toBakerInput()
        );
        assertEquals(ModelPrototype.FIRE_MULTIPLANE,
                QuadLodBaker.inferBakedFallbackPrototype(fireQuads, 4, 5, 6, false, false, true));

        List<QuadLodBaker.InputQuad> torchQuads = List.of(
                emissiveCutoutQuad(4.4f, 5f, 6.4f, 0.125f, 0.5f).toBakerInput(),
                emissiveCutoutQuad(4.4f, 5f, 6.5f, 0.125f, 0.5f).toBakerInput(),
                emissiveCutoutQuad(4.5f, 5f, 6.4f, 0.125f, 0.5f).toBakerInput()
        );
        assertFalse(QuadLodBaker.inferBakedFallbackPrototype(torchQuads, 4, 5, 6, false, false, true)
                == ModelPrototype.FIRE_MULTIPLANE,
                "Small torch planes must NOT match FIRE_MULTIPLANE");
    }

    @Test
    void detectsHorizontalXAndZ1dChainsAndBreaksOnColorUvOrBlockStateMismatch() {
        CompiledLodTable table = MicroLodGsonLoader.defaultTable();
        int chainSlot = table.ruleNameToSlot().get("chain_1d");
        int singleFaceSlot = table.ruleNameToSlot().get("single_face");

        List<GeneralQuadLayout.GeneralQuad> quads = new ArrayList<>();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars = new ArrayList<>();
        addTrack(quads, sidecars, 2f, 4.0625f, 7f, 0xFF0000FF, 0.0f, singleFaceSlot);
        addTrack(quads, sidecars, 3f, 4.0625f, 7f, 0xFF0000FF, 0.0f, singleFaceSlot);
        addTrack(quads, sidecars, 4f, 4.0625f, 7f, 0xFF0000FF, 0.0f, singleFaceSlot);
        addTrack(quads, sidecars, 5f, 4.0625f, 7f, 0xFF000080, 0.0f, singleFaceSlot); // color break!

        addTrack(quads, sidecars, 10f, 4.0625f, 1f, 0xFFFFFFFF, 0.25f, singleFaceSlot);
        addTrack(quads, sidecars, 10f, 4.0625f, 2f, 0xFFFFFFFF, 0.25f, singleFaceSlot);
        addTrack(quads, sidecars, 10f, 4.0625f, 3f, 0xFFFFFFFF, 0.50f, singleFaceSlot); // UV break!

        int[] sameStates = new int[] { 101, 101, 101, 101, 303, 303, 303 };
        QuadLodBaker.bakeHorizontalChains(quads, sidecars, sameStates, table);

        for (int i = 0; i < 3; i++) {
            GeneralQuadLayout.GeneralQuad q = quads.get(i);
            StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar s = sidecars.get(i);
            assertTrue(GeneralQuadLayout.hasLodSidecar(q.packedMeta()));
            assertEquals(chainSlot, StaticGeneralLodSidecarLayout.lodProfileId(s.lodMeta()));
            assertTrue(StaticGeneralLodSidecarLayout.canStretch(s.lodMeta()));
            assertEquals(GeneralQuadLayout.CHAIN_AXIS_X, StaticGeneralLodSidecarLayout.chainAxis(s.chainMeta()));
            assertEquals(i, StaticGeneralLodSidecarLayout.chainRank(s.chainMeta()));
            assertEquals(2 - i, StaticGeneralLodSidecarLayout.chainRemaining(s.chainMeta()));
        }
        assertEquals(singleFaceSlot, StaticGeneralLodSidecarLayout.lodProfileId(sidecars.get(3).lodMeta()),
                "Quad with different color must break the 1D chain");

        assertEquals(chainSlot, StaticGeneralLodSidecarLayout.lodProfileId(sidecars.get(4).lodMeta()));
        assertEquals(GeneralQuadLayout.CHAIN_AXIS_Z, StaticGeneralLodSidecarLayout.chainAxis(sidecars.get(4).chainMeta()));
        assertEquals(0, StaticGeneralLodSidecarLayout.chainRank(sidecars.get(4).chainMeta()));
        assertEquals(1, StaticGeneralLodSidecarLayout.chainRemaining(sidecars.get(4).chainMeta()));
        assertEquals(singleFaceSlot, StaticGeneralLodSidecarLayout.lodProfileId(sidecars.get(6).lodMeta()),
                "Curved rail with different UV must break the 1D chain");

        // BlockState identity change breaks chains even with identical UV and color
        List<GeneralQuadLayout.GeneralQuad> stateSplitQuads = new ArrayList<>();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> stateSplitSidecars = new ArrayList<>();
        addTrack(stateSplitQuads, stateSplitSidecars, 2f, 4.0625f, 7f, 0xFFFFFFFF, 0.0f, singleFaceSlot);
        addTrack(stateSplitQuads, stateSplitSidecars, 3f, 4.0625f, 7f, 0xFFFFFFFF, 0.0f, singleFaceSlot);
        addTrack(stateSplitQuads, stateSplitSidecars, 4f, 4.0625f, 7f, 0xFFFFFFFF, 0.0f, singleFaceSlot);
        QuadLodBaker.bakeHorizontalChains(stateSplitQuads, stateSplitSidecars, new int[] { 101, 101, 202 }, table);
        assertEquals(chainSlot, StaticGeneralLodSidecarLayout.lodProfileId(stateSplitSidecars.get(0).lodMeta()));
        assertEquals(chainSlot, StaticGeneralLodSidecarLayout.lodProfileId(stateSplitSidecars.get(1).lodMeta()));
        assertEquals(1, StaticGeneralLodSidecarLayout.chainRemaining(stateSplitSidecars.get(0).chainMeta()));
        assertEquals(singleFaceSlot, StaticGeneralLodSidecarLayout.lodProfileId(stateSplitSidecars.get(2).lodMeta()),
                "Different BlockState hash must prevent merging across state boundaries");

        // Player-placed leaves wall (leaves_shell_0, identical persistent=true BlockState) must NEVER promote to chain_1d
        int leavesShell0Slot = table.ruleNameToSlot().get("leaves_shell_0");
        List<GeneralQuadLayout.GeneralQuad> leavesWall = new ArrayList<>();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> leavesSidecars = new ArrayList<>();
        addTrack(leavesWall, leavesSidecars, 2f, 5f, 7f, 0xFF00AA00, 0.0f, leavesShell0Slot);
        addTrack(leavesWall, leavesSidecars, 3f, 5f, 7f, 0xFF00AA00, 0.0f, leavesShell0Slot);
        addTrack(leavesWall, leavesSidecars, 4f, 5f, 7f, 0xFF00AA00, 0.0f, leavesShell0Slot);
        QuadLodBaker.bakeHorizontalChains(leavesWall, leavesSidecars, new int[] { 777, 777, 777 }, table);
        for (StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar leafSidecar : leavesSidecars) {
            assertEquals(leavesShell0Slot, StaticGeneralLodSidecarLayout.lodProfileId(leafSidecar.lodMeta()),
                    "leaves_shell_0 wall must never be promoted into chain_1d");
            assertFalse(StaticGeneralLodSidecarLayout.canStretch(leafSidecar.lodMeta()));
        }
    }

    @Test
    void classifiesGlassShellsBlacklistAndWaterFluidThroughCompiledLodTable() {
        CompiledLodTable table = new MicroLodGsonLoader().reload(List.of(
                MicroLodGsonLoader.readClasspathDefaultJson(),
                """
                {
                  "disabledBlocks": ["minecraft:tinted_glass"],
                  "rules": [
                    {
                      "name": "glass_inner",
                      "excludeBlocks": ["minecraft:black_stained_glass"]
                    }
                  ]
                }
                """
        ), null).table();

        assertFalse(table.ruleNameToSlot().containsKey("stained_glass_outer"),
                "stained_glass_outer (translucent_to_opaque) must be physically deleted from default.json");
        assertFalse(table.ruleNameToSlot().containsKey("fluid_water"),
                "fluid_water (translucent_to_opaque) must be physically deleted from default.json");
        int glassInnerSlot = table.ruleNameToSlot().get("glass_inner");

        // Outer stained glass (depth 0) stays CUTOUT_LOD_PROTECTED (never promoted to opaque)
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED, table.resolveSlot(new CompiledLodTable.MatchInput(
                "minecraft:red_stained_glass", Set.of(), ModelPrototype.CUBE_GLASS,
                "TRANSLUCENT", false, false, 0)));
        assertEquals(glassInnerSlot, table.resolveSlot(new CompiledLodTable.MatchInput(
                "minecraft:red_stained_glass", Set.of(), ModelPrototype.CUBE_GLASS,
                "TRANSLUCENT", false, false, 1)));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED, table.resolveSlot(new CompiledLodTable.MatchInput(
                "minecraft:tinted_glass", Set.of(), ModelPrototype.CUBE_GLASS,
                "TRANSLUCENT", false, false, 1)));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED, table.resolveSlot(new CompiledLodTable.MatchInput(
                "minecraft:black_stained_glass", Set.of(), ModelPrototype.CUBE_GLASS,
                "TRANSLUCENT", false, false, 1)));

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
        solidOpaque[VoxelCoords.paddedIndex(5, 5, 4)] = false;
        assertEquals(0, PhysicalCutoutLodClassifier.glassFaceDepth(
                QuadDirection.NORTH, 5, 5, 5, glassFullCube, solidOpaque),
                "Exposed exterior front glass face must remain outer shell (depth 0) even with 5 neighbors");
        assertEquals(1, PhysicalCutoutLodClassifier.glassFaceDepth(
                QuadDirection.SOUTH, 5, 5, 5, glassFullCube, solidOpaque),
                "Enclosed glass face abutting another glass block must classify as inner (depth 1)");

        // Border glass_inner residency deferral: unloaded SOUTH neighbor chunk forces depth 0 on z=15 SOUTH face!
        glassFullCube[VoxelCoords.paddedIndex(5, 5, 15)] = true;
        glassFullCube[VoxelCoords.paddedIndex(5, 5, 16)] = true;
        int maskWithoutSouth = 0x3F & ~(1 << QuadDirection.SOUTH.dir());
        assertEquals(0, PhysicalCutoutLodClassifier.glassFaceDepth(
                QuadDirection.SOUTH, 5, 5, 15, glassFullCube, solidOpaque, maskWithoutSouth),
                "Border glass face facing unloaded neighbor chunk must defer glass_inner (stay depth 0)");
        assertEquals(1, PhysicalCutoutLodClassifier.glassFaceDepth(
                QuadDirection.SOUTH, 5, 5, 15, glassFullCube, solidOpaque, 0x3F),
                "Border glass face classifies as inner (depth 1) once neighbor chunk is resident");

        List<GeneralQuadLayout.GeneralQuad> waterOut = new ArrayList<>();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> waterSidecars = new ArrayList<>();
        FluidQuadExtractor.extractCell(
                (x, y, z) -> (x == 2 && y == 3 && z == 4)
                        ? new FluidQuadExtractor.FluidCell(FluidQuadExtractor.FluidKind.WATER, 0.875f, false, 0xFF3F76E4)
                        : FluidQuadExtractor.FluidCell.EMPTY,
                (x, y, z, d) -> d == QuadDirection.UP,
                2, 3, 4, 0f, 0f, 0.1f, 0.1f, 0f, 0f, 0.1f, 0.1f,
                table, "minecraft:water", Set.of(), waterOut, waterSidecars, 16);
        assertEquals(1, waterOut.size());
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                StaticGeneralLodSidecarLayout.lodProfileId(waterSidecars.get(0).lodMeta()),
                "Water must stay CUTOUT_LOD_PROTECTED (never opaque-promoted via translucent_to_opaque)");

        List<GeneralQuadLayout.GeneralQuad> lavaOut = new ArrayList<>();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> lavaSidecars = new ArrayList<>();
        FluidQuadExtractor.extractCell(
                (x, y, z) -> (x == 2 && y == 3 && z == 4)
                        ? new FluidQuadExtractor.FluidCell(FluidQuadExtractor.FluidKind.LAVA, 0.875f, false, 0xFFFFFFFF)
                        : FluidQuadExtractor.FluidCell.EMPTY,
                (x, y, z, d) -> d == QuadDirection.UP,
                2, 3, 4, 0f, 0f, 0.1f, 0.1f, 0f, 0f, 0.1f, 0.1f,
                table, "minecraft:lava", Set.of(), lavaOut, lavaSidecars, 16);
        assertEquals(1, lavaOut.size());
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                StaticGeneralLodSidecarLayout.lodProfileId(lavaSidecars.get(0).lodMeta()));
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

    private static void addTrack(
            List<GeneralQuadLayout.GeneralQuad> quads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars,
            float x, float y, float z, int packedColor, float uvU0, int slot) {
        int meta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, QuadDirection.UP.dir(), true, false, slot != 0, 5);
        quads.add(new GeneralQuadLayout.GeneralQuad(
                x, y, z, meta,
                1f, 0f, 0f, packedColor,
                0f, 0f, 1f, GeneralQuadLayout.packCutoutMaskAndOct16(0, 128, 128),
                uvU0, 0f, 0.0625f, 0f, 0f, 0.0625f,
                0xFFFFFFFF, 0xF0F0F0F0));
        sidecars.add(new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(
                StaticGeneralLodSidecarLayout.packLodMeta(slot, 0, QuadDirection.UP.dir(), 0, false, false),
                0));
    }
}
