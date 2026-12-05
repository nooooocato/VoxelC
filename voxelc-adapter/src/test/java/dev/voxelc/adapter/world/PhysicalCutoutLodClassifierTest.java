package dev.voxelc.adapter.world;

import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.lod.QuadLodBaker;
import dev.voxelc.core.meshing.SectionSnapshot;
import dev.voxelc.core.meshing.VoxelCoords;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link PhysicalCutoutLodClassifier} and its {@code 18^3} 3-step Manhattan
 * shell-depth integration in {@link SubchunkExtractor}.
 */
final class PhysicalCutoutLodClassifierTest {

    private static final SubchunkExtractor.BlockClassification SOLID_STONE =
            new SubchunkExtractor.BlockClassification(
                    true, false, FluidQuadExtractor.FluidKind.NONE, 0f, 1.0f, false, false,
                    0xFFFFFFFF, 0f, 0f, true, 0, true, false);

    private static final SubchunkExtractor.BlockClassification HIGH_FILL_LEAVES =
            new SubchunkExtractor.BlockClassification(
                    false, false, FluidQuadExtractor.FluidKind.NONE, 0f, 0.2f, true, true,
                    0xFFFFFFFF, 0f, 0f, false, 0, true, true);

    private static final SubchunkExtractor.BlockClassification LOW_FILL_GLASS =
            new SubchunkExtractor.BlockClassification(
                    false, false, FluidQuadExtractor.FluidKind.NONE, 0f, 1.0f, true, true,
                    0xFFFFFFFF, 0f, 0f, false, 0, true, false);

    private static final SubchunkExtractor.BlockClassification NON_COLLIDING_FOLIAGE =
            new SubchunkExtractor.BlockClassification(
                    false, false, FluidQuadExtractor.FluidKind.NONE, 0f, 1.0f, true, true,
                    0xFFFFFFFF, 0f, 0f, false, 0, false, false);

    @Test
    void volumetricHighFillCubeAssignsShell0To3AndStaticallyCullsDepth4Plus() {
        // 9x9x9 cube of high-fill volumetric leaves at [2..10]^3 surrounded by air.
        // Outer layer (x=2,10) is Shell 0 (depth 0), depth 1..3 map to tags 2..4,
        // and the center core (x=6, depth >= 4) faces are statically culled on CPU.
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);

        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                if (x >= 2 && x <= 10 && y >= 2 && y <= 10 && z >= 2 && z <= 10) {
                    return HIGH_FILL_LEAVES;
                }
                return SubchunkExtractor.BlockClassification.AIR;
            }

            @Override
            public int samplePackedLight(int x, int y, int z) {
                return 0xF0;
            }

            @Override
            public dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                    int x, int y, int z, QuadDirection dir) {
                return new dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial(1, 0, false);
            }

            @Override
            public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                if (x < 2 || x > 10 || y < 2 || y > 10 || z < 2 || z > 10) {
                    return List.of();
                }
                // Emit +X face for cells on the y=6, z=6 centerline to inspect tags across x=2..10.
                if (y == 6 && z == 6) {
                    return List.of(unitQuad(x, y, z, QuadDirection.EAST, GeneralQuadLayout.LAYER_CUTOUT, false));
                }
                return List.of();
            }

            @Override
            public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                return false;
            }
        };

        CompiledLodTable table = MicroLodGsonLoader.shared().activeTable();
        int shell0 = table.ruleNameToSlot().get("leaves_shell_0");
        int shell1 = table.ruleNameToSlot().get("leaves_shell_1");
        int shell2 = table.ruleNameToSlot().get("leaves_shell_2");
        int shell3 = table.ruleNameToSlot().get("leaves_shell_3");

        SubchunkExtractor.ExtractedSection res = SubchunkExtractor.extract(source, palette);
        List<GeneralQuadLayout.GeneralQuad> quads = res.stream1Quads();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars = res.stream1LodSidecars();
        assertEquals(7, quads.size(), "x=5 and x=6 interior faces (depth >= 4) must be statically culled");
        assertEquals(shell1, profileAtX(quads, sidecars, 3f));
        assertEquals(shell2, profileAtX(quads, sidecars, 4f));
        assertEquals(shell3, profileAtX(quads, sidecars, 5f));
        assertEquals(shell3, profileAtX(quads, sidecars, 8f));
        assertEquals(shell2, profileAtX(quads, sidecars, 9f));
        assertEquals(shell1, profileAtX(quads, sidecars, 10f));
        assertEquals(shell0, profileAtX(quads, sidecars, 11f));
        assertTrue(SectionMetaLayout.computeSortedBounds(quads, sidecars, table::survivalBucket).valid());
    }

    @Test
    void classifiesLowFillGlassOverlayClutterAndProtectedCutoutsPurelyByPhysicalProperties() {
        assertTrue(PhysicalCutoutLodClassifier.isVolumetricHighFillRatio(0.55f));
        assertTrue(PhysicalCutoutLodClassifier.isVolumetricHighFillRatio(0.85f));
        assertFalse(PhysicalCutoutLodClassifier.isVolumetricHighFillRatio(0.549f));
        assertFalse(PhysicalCutoutLodClassifier.isVolumetricHighFillRatio(0.15f));

        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);

        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                // Solid stone backing block at (4, 5, 5) for overlay test
                if (x == 4 && y == 5 && z == 5) {
                    return SOLID_STONE;
                }
                // (5, 5, 5): non-colliding thin overlay sitting 0.05 off x=4 solidOpaque face (+X normal)
                // AND a non-overlay clutter cross-quad in the same cell or (7, 5, 5)
                if (x == 5 && y == 5 && z == 5) {
                    return NON_COLLIDING_FOLIAGE;
                }
                // (7, 5, 5): non-colliding foliage clutter (tall grass)
                if (x == 7 && y == 5 && z == 5) {
                    return NON_COLLIDING_FOLIAGE;
                }
                // (9, 5, 5): low-fill glass / iron bars (colliding, volumetricCutout=false)
                if (x == 9 && y == 5 && z == 5) {
                    return LOW_FILL_GLASS;
                }
                // (11, 5, 5): emissive non-colliding cutout (e.g. glow torch/lichen)
                if (x == 11 && y == 5 && z == 5) {
                    return NON_COLLIDING_FOLIAGE;
                }
                return SubchunkExtractor.BlockClassification.AIR;
            }

            @Override
            public int samplePackedLight(int x, int y, int z) {
                return 0xF0;
            }

            @Override
            public dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                    int x, int y, int z, QuadDirection dir) {
                return new dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial(1, 0, false);
            }

            @Override
            public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                if (x == 5 && y == 5 && z == 5) {
                    // Thin vine/lichen overlay at x = 5.05 facing +X (outward from stone at x=4)
                    return List.of(new SubchunkExtractor.StaticModelQuad(
                            5.05f, 5.0f, 5.0f,
                            5.05f, 6.0f, 5.0f,
                            5.05f, 5.0f, 6.0f,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            false,
                            null, // even without cardinalHint, normal is (+1, 0, 0)
                            0xFFFFFFFF, 1,
                            0f, 0f, 1f, 0f, 0f, 1f,
                            0xFFFFFFFF, 0xF0F0F0F0));
                }
                if (x == 7 && y == 5 && z == 5) {
                    // Diagonal grass cross quad (non-full, non-colliding, non-emissive)
                    return List.of(new SubchunkExtractor.StaticModelQuad(
                            7.15f, 5.0f, 5.15f,
                            7.85f, 5.0f, 5.85f,
                            7.15f, 5.8f, 5.15f,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            false,
                            null,
                            0xFFFFFFFF, 2,
                            0f, 0f, 1f, 0f, 0f, 1f,
                            0xFFFFFFFF, 0xF0F0F0F0));
                }
                if (x == 9 && y == 5 && z == 5) {
                    return List.of(unitQuad(9, 5, 5, QuadDirection.EAST, GeneralQuadLayout.LAYER_CUTOUT, false));
                }
                if (x == 11 && y == 5 && z == 5) {
                    return List.of(unitQuad(11, 5, 5, QuadDirection.UP, GeneralQuadLayout.LAYER_CUTOUT, true));
                }
                return List.of();
            }

            @Override
            public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                return false;
            }
        };

        CompiledLodTable table = MicroLodGsonLoader.shared().activeTable();
        int overlaySlot = table.ruleNameToSlot().get("single_face");
        int clutterSlot = table.ruleNameToSlot().get("cross_plant");

        SubchunkExtractor.ExtractedSection res = SubchunkExtractor.extract(source, palette);
        List<GeneralQuadLayout.GeneralQuad> quads = res.stream1Quads();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars = res.stream1LodSidecars();
        assertEquals(4, quads.size());

        // (c) Solid-backed overlay at x=5.05 -> single_face
        assertEquals(overlaySlot, profileAtX(quads, sidecars, 5.05f));
        // (d) Non-colliding foliage clutter at x=7.15 -> cross_plant
        assertEquals(clutterSlot, profileAtX(quads, sidecars, 7.15f));
        // (b) Low-fill colliding glass at x=10 (EAST face of x=9) -> Protected (0)
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED, profileAtX(quads, sidecars, 10.0f));
        // (e) Emissive cutout at x=11 -> Protected (0)
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED, profileAtX(quads, sidecars, 11.0f));
        // Survival-order sort guarantees valid monotonic prefix bounds in SectionMeta.reserved.xy
        assertTrue(SectionMetaLayout.computeSortedBounds(quads, sidecars, table::survivalBucket).valid(),
                "SubchunkExtractor stream1Quads must be sorted by Cutout LOD survival order");
    }

    @Test
    void classifiesHangingVineChainsPhysicallyWithoutOct16CorruptionOrSameColumnCollision() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);

        // Two disconnected hanging vine strands in the same (x=3, z=4) column:
        // Strand A: y = 10..12, Strand B: y = 2..4. Both use cullface==null vertical thin sheets at x=3.0625.
        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                if (x == 3 && z == 4 && ((y >= 10 && y <= 12) || (y >= 2 && y <= 4))) {
                    return NON_COLLIDING_FOLIAGE;
                }
                return SubchunkExtractor.BlockClassification.AIR;
            }

            @Override
            public int samplePackedLight(int x, int y, int z) {
                return 0xF0;
            }

            @Override
            public dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                    int x, int y, int z, QuadDirection dir) {
                return new dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial(1, 0, false);
            }

            @Override
            public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                if (x == 3 && z == 4 && ((y >= 10 && y <= 12) || (y >= 2 && y <= 4))) {
                    return List.of(new SubchunkExtractor.StaticModelQuad(
                            3.0625f, y, 4.0f,
                            3.0625f, y + 1.0f, 4.0f,
                            3.0625f, y, 5.0f,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            false,
                            null, // cullface == null like vanilla vine.json
                            0xFFFFFFFF, 7,
                            0f, 0f, 1f, 0f, 0f, 1f,
                            0xFFFFFFFF, 0xF0F0F0F0));
                }
                return List.of();
            }

            @Override
            public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                return false;
            }
        };

        CompiledLodTable table = MicroLodGsonLoader.shared().activeTable();
        int chainSlot = table.ruleNameToSlot().get("chain_1d");
        SubchunkExtractor.ExtractedSection res = SubchunkExtractor.extract(source, palette);
        List<GeneralQuadLayout.GeneralQuad> quads = res.stream1Quads();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars = res.stream1LodSidecars();
        assertEquals(6, quads.size());

        int idxA = -1;
        int idxB = -1;
        for (int i = 0; i < quads.size(); i++) {
            if (Math.abs(quads.get(i).originY() - 12.0f) < 1e-3f) {
                idxA = i;
            } else if (Math.abs(quads.get(i).originY() - 4.0f) < 1e-3f) {
                idxB = i;
            }
        }
        assertTrue(idxA >= 0 && idxB >= 0);
        GeneralQuadLayout.GeneralQuad topStrandA = quads.get(idxA);
        StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sideA = sidecars.get(idxA);
        StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sideB = sidecars.get(idxB);

        assertEquals(chainSlot, StaticGeneralLodSidecarLayout.lodProfileId(sideA.lodMeta()));
        assertEquals(chainSlot, StaticGeneralLodSidecarLayout.lodProfileId(sideB.lodMeta()));
        assertTrue(StaticGeneralLodSidecarLayout.canStretch(sideA.lodMeta()));
        assertEquals(QuadDirection.EAST.dir(), GeneralQuadLayout.normalDirHint(topStrandA.packedMeta()),
                "Axis-aligned hanging vine must receive cardinal dirHint so oct16 normal is never corrupted");
        int colIdA = StaticGeneralLodSidecarLayout.chainStrandHash(sideA.chainMeta());
        int colIdB = StaticGeneralLodSidecarLayout.chainStrandHash(sideB.chainMeta());
        assertTrue(colIdA != colIdB,
                "Disconnected vine strands in the same (x, z) column must not collide in colId hash");

        // Diagonal cross_chain_1d quad keeps NORMAL_DIR_HINT_OCT16 intact while packing chain metadata cleanly.
        int crossChainSlot = table.ruleNameToSlot().get("cross_chain_1d");
        SubchunkExtractor.StaticModelQuad diagonalQuad = new SubchunkExtractor.StaticModelQuad(
                3.15f, 5.0f, 4.15f,
                3.85f, 5.0f, 4.85f,
                3.15f, 6.0f, 4.15f,
                GeneralQuadLayout.LAYER_CUTOUT, false, null,
                0xFFFFFFFF, 7, 0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0);
        QuadLodBaker.BakedQuadEntry encodedDiagEntry = QuadLodBaker.bakeCellQuadsWithSidecars(
                table,
                new CompiledLodTable.MatchInput(
                        "", Set.of(), ModelPrototype.CROSS, "CUTOUT", false, true, 0),
                3, 5, 4, 1, 2, 19, true, List.of(diagonalQuad.toBakerInput())).getFirst();
        GeneralQuadLayout.GeneralQuad encodedDiag = encodedDiagEntry.quad();
        StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar encodedDiagSidecar = encodedDiagEntry.sidecar();
        assertEquals(crossChainSlot, StaticGeneralLodSidecarLayout.lodProfileId(encodedDiagSidecar.lodMeta()));
        assertEquals(GeneralQuadLayout.NORMAL_DIR_HINT_OCT16, GeneralQuadLayout.normalDirHint(encodedDiag.packedMeta()));
        assertTrue(StaticGeneralLodSidecarLayout.canStretch(encodedDiagSidecar.lodMeta()));
        assertEquals(1, StaticGeneralLodSidecarLayout.chainRank(encodedDiagSidecar.chainMeta()));
        assertEquals(2, StaticGeneralLodSidecarLayout.chainRemaining(encodedDiagSidecar.chainMeta()));
    }

    @Test
    void classifiesCollidingConesBambooLongRangeRailsAndEnergizedRedstoneSafely() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        SubchunkExtractor.BlockClassification collidingCutout = new SubchunkExtractor.BlockClassification(
                false, false, FluidQuadExtractor.FluidKind.NONE, 0f, 1.0f, true, true,
                0xFFFFFFFF, 0f, 0f, false, 0, true, false);
        SubchunkExtractor.BlockClassification redstoneCell = NON_COLLIDING_FOLIAGE;

        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                if ((x == 2 && z == 2 && (y == 4 || y == 5))
                        || (x == 4 && z == 2 && (y == 4 || y == 5))
                        || (x == 6 && z == 2 && (y == 4 || y == 5))) {
                    return collidingCutout;
                }
                if ((y == 4 && z == 6 && (x == 2 || x == 3))
                        || (y == 4 && z == 8 && (x == 2 || x == 3))) {
                    return redstoneCell;
                }
                return SubchunkExtractor.BlockClassification.AIR;
            }

            @Override
            public int samplePackedLight(int x, int y, int z) {
                return 0xF0;
            }

            @Override
            public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(int x, int y, int z, QuadDirection dir) {
                return new SectionSnapshot.FaceMaterial(1, 0, false);
            }

            @Override
            public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                if (z == 2 && (x == 2 || x == 4)) {
                    return List.of(new SubchunkExtractor.StaticModelQuad(
                            x + 0.1f, y, z + 0.1f, x + 0.9f, y, z + 0.9f, x + 0.1f, y + 1f, z + 0.1f,
                            GeneralQuadLayout.LAYER_CUTOUT, false, null, 0xFFFFFFFF, 1,
                            0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0));
                }
                if (z == 2 && x == 6) {
                    return List.of(new SubchunkExtractor.StaticModelQuad(
                            x + 0.4375f, y, z + 0.4375f, x + 0.5625f, y, z + 0.4375f,
                            x + 0.4375f, y + 1f, z + 0.4375f,
                            GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.NORTH, 0xFFFFFFFF, 1,
                            0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0));
                }
                int tint = (z == 8) ? (x == 2 ? 0xFF0000FF : 0xFF0000D0) : 0xFFFFFFFF;
                int layer = (z == 8) ? GeneralQuadLayout.LAYER_TRANSLUCENT : GeneralQuadLayout.LAYER_CUTOUT;
                return List.of(new SubchunkExtractor.StaticModelQuad(
                        x, y + 0.0625f, z, x + 1f, y + 0.0625f, z, x, y + 0.0625f, z + 1f,
                        layer, false, QuadDirection.UP, tint, 1,
                        0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0));
            }

            @Override
            public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                return false;
            }

            @Override
            public ModelPrototype modelPrototype(int x, int y, int z) {
                if (z == 2 && (x == 2 || x == 4)) {
                    return ModelPrototype.CROSS;
                }
                if (z == 2 && x == 6) {
                    return ModelPrototype.FLAT_SHEET;
                }
                if (z == 6 || z == 8) {
                    return ModelPrototype.FLAT_SHEET;
                }
                return ModelPrototype.UNKNOWN;
            }

            @Override
            public String blockId(int x, int y, int z) {
                if (z == 2 && x == 2) {
                    return "minecraft:pointed_dripstone";
                }
                if (z == 2 && x == 4) {
                    return "minecraft:sulfur_spike";
                }
                if (z == 2 && x == 6) {
                    return "minecraft:bamboo";
                }
                if (z == 6) {
                    return "minecraft:rail";
                }
                if (z == 8) {
                    return "minecraft:redstone_wire";
                }
                return "";
            }

            @Override
            public Set<String> blockTags(int x, int y, int z) {
                return z == 6 ? Set.of("#minecraft:rails") : Set.of();
            }

            @Override
            public int blockStateHash(int x, int y, int z) {
                return z == 8 ? (x == 2 ? 1001 : 1002) : 500;
            }
        };

        CompiledLodTable table = MicroLodGsonLoader.shared().activeTable();
        int crossSlot = table.ruleNameToSlot().get("cross_plant");
        int chainSlot = table.ruleNameToSlot().get("chain_1d");
        int railWireSlot = table.ruleNameToSlot().get("rail_and_wire");

        SubchunkExtractor.ExtractedSection res = SubchunkExtractor.extract(source, palette);
        List<GeneralQuadLayout.GeneralQuad> quads = res.stream1Quads();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars = res.stream1LodSidecars();

        StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar dripY4 = sidecarAt(quads, sidecars, 2.1f, 4.0f, 2.1f);
        StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar dripY5 = sidecarAt(quads, sidecars, 2.1f, 5.0f, 2.1f);
        assertEquals(crossSlot, StaticGeneralLodSidecarLayout.lodProfileId(dripY4.lodMeta()));
        assertFalse(StaticGeneralLodSidecarLayout.canStretch(dripY4.lodMeta()),
                "Tapered pointed_dripstone cone must keep tip silhouette unstretched");
        assertEquals(StaticGeneralLodSidecarLayout.coherentHash(dripY4.lodMeta()),
                StaticGeneralLodSidecarLayout.coherentHash(dripY5.lodMeta()),
                "Pointed dripstone segments in a column must share coherentHash without per-block checkerboard");

        StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sulfurY4 = sidecarAt(quads, sidecars, 4.1f, 4.0f, 2.1f);
        assertEquals(crossSlot, StaticGeneralLodSidecarLayout.lodProfileId(sulfurY4.lodMeta()));

        StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar bambooY4 = sidecarAt(quads, sidecars, 6.4375f, 4.0f, 2.4375f);
        assertEquals(chainSlot, StaticGeneralLodSidecarLayout.lodProfileId(bambooY4.lodMeta()));
        assertTrue(StaticGeneralLodSidecarLayout.canStretch(bambooY4.lodMeta()),
                "Bamboo stalk must simplify along Y growth direction");

        StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar railX2 = sidecarAt(quads, sidecars, 2.0f, 4.0625f, 6.0f);
        assertEquals(railWireSlot, StaticGeneralLodSidecarLayout.lodProfileId(railX2.lodMeta()));
        assertTrue(StaticGeneralLodSidecarLayout.canStretch(railX2.lodMeta()));
        assertEquals(120, table.gpuProfiles()[railWireSlot].chainDistances() & 0xFF);

        StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar redX2 = sidecarAt(quads, sidecars, 2.0f, 4.0625f, 8.0f);
        StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar redX3 = sidecarAt(quads, sidecars, 3.0f, 4.0625f, 8.0f);
        assertEquals(railWireSlot, StaticGeneralLodSidecarLayout.lodProfileId(redX2.lodMeta()));
        assertFalse(StaticGeneralLodSidecarLayout.canStretch(redX2.lodMeta()),
                "Differing-power energized redstone cells must NOT merge/stretch");
        assertFalse(StaticGeneralLodSidecarLayout.canStretch(redX3.lodMeta()));
    }

    @Test
    void computesShellDepthFromModelPrototypeCubeVolumetricEvenWhenClassificationFlagIsFalse() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        SubchunkExtractor.BlockClassification unflaggedLeaf = new SubchunkExtractor.BlockClassification(
                false, false, FluidQuadExtractor.FluidKind.NONE, 0f, 1.0f, true, true,
                0xFFFFFFFF, 0f, 0f, false, 0, true, false);
        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                if (x >= 2 && x <= 6 && y >= 2 && y <= 6 && z >= 2 && z <= 6) {
                    return unflaggedLeaf;
                }
                return SubchunkExtractor.BlockClassification.AIR;
            }

            @Override
            public ModelPrototype modelPrototype(int x, int y, int z) {
                if (x >= 2 && x <= 6 && y >= 2 && y <= 6 && z >= 2 && z <= 6) {
                    return ModelPrototype.CUBE_VOLUMETRIC;
                }
                return ModelPrototype.UNKNOWN;
            }

            @Override
            public int samplePackedLight(int x, int y, int z) {
                return 0xF0;
            }

            @Override
            public dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                    int x, int y, int z, QuadDirection dir) {
                return new dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial(1, 0, false);
            }

            @Override
            public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                if (x == 4 && y == 4 && z == 4) {
                    return List.of(unitQuad(x, y, z, QuadDirection.EAST, GeneralQuadLayout.LAYER_CUTOUT, false));
                }
                return List.of();
            }

            @Override
            public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                return false;
            }
        };

        CompiledLodTable table = MicroLodGsonLoader.shared().activeTable();
        int shell2 = table.ruleNameToSlot().get("leaves_shell_2");
        SubchunkExtractor.ExtractedSection res = SubchunkExtractor.extract(source, palette);
        assertEquals(1, res.stream1Quads().size());
        assertEquals(shell2, StaticGeneralLodSidecarLayout.lodProfileId(res.stream1LodSidecars().getFirst().lodMeta()));
    }

    private static StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecarAt(
            List<GeneralQuadLayout.GeneralQuad> quads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars,
            float ox, float oy, float oz) {
        for (int i = 0; i < quads.size(); i++) {
            GeneralQuadLayout.GeneralQuad q = quads.get(i);
            if (Math.abs(q.originX() - ox) < 1e-3f
                    && Math.abs(q.originY() - oy) < 1e-3f
                    && Math.abs(q.originZ() - oz) < 1e-3f) {
                return GeneralQuadLayout.hasLodSidecar(q.packedMeta())
                        ? sidecars.get(i)
                        : StaticGeneralLodSidecarLayout.EMPTY;
            }
        }
        throw new AssertionError("No quad at (" + ox + ", " + oy + ", " + oz + ")");
    }

    private static int profileAtX(
            List<GeneralQuadLayout.GeneralQuad> quads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars,
            float expectedOriginX) {
        for (int i = 0; i < quads.size(); i++) {
            GeneralQuadLayout.GeneralQuad q = quads.get(i);
            if (Math.abs(q.originX() - expectedOriginX) < 1e-3f) {
                return GeneralQuadLayout.hasLodSidecar(q.packedMeta())
                        ? StaticGeneralLodSidecarLayout.lodProfileId(sidecars.get(i).lodMeta())
                        : GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
            }
        }
        throw new AssertionError("No quad found at originX=" + expectedOriginX);
    }

    private static SubchunkExtractor.StaticModelQuad unitQuad(
            int x, int y, int z, QuadDirection dir, int layer, boolean emissive) {
        if (dir == QuadDirection.EAST) {
            return new SubchunkExtractor.StaticModelQuad(
                    x + 1f, y, z,
                    x + 1f, y + 1f, z,
                    x + 1f, y, z + 1f,
                    layer, emissive, dir, 0xFFFFFFFF, 1,
                    0f, 0f, 1f, 0f, 0f, 1f,
                    0xFFFFFFFF, 0xF0F0F0F0);
        }
        return new SubchunkExtractor.StaticModelQuad(
                x, y + 1f, z,
                x, y + 1f, z + 1f,
                x + 1f, y + 1f, z,
                layer, emissive, dir, 0xFFFFFFFF, 1,
                0f, 0f, 1f, 0f, 0f, 1f,
                0xFFFFFFFF, 0xF0F0F0F0);
    }
}
