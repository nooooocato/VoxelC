package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * L0 unit tests for Track {@code U3} {@code FR-2} Porter-Duff anti-baldness rollup ({@code LOD 1 ->
 * 4}), {@code Revised K1} natural canopy vs log-cabin dominance, {@code Revised K4} directional
 * canopy AO, {@code FLORA_SPLAT_KAPPA = 1.45f}, tall-grass dedup, bare-stalk suppression,
 * dust-speck pruning, and pure-{@code MAX} night emissive propagation.
 */
final class AntiBaldnessRollupTest {

    private static final int STONE = 1;
    private static final int CASTLE_BRICK = 2;
    private static final int NATURAL_LEAVES = 3;
    private static final int PERSISTENT_LEAVES = 4;
    private static final int VERTICAL_LOG = 5;
    private static final int GRASS_BLOCK = 6;
    private static final int TALL_GRASS_LOWER = 7;
    private static final int TALL_GRASS_UPPER = 8;
    private static final int BAMBOO_STALK = 9;
    private static final int LANTERN = 10;

    private static BlockStateDescriptorTable buildDescriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        b.set(
                STONE,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                0,
                0xFF7A7A7A,
                0f,
                0f);
        b.set(
                CASTLE_BRICK,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.STRUCTURE.mask(),
                0,
                0,
                1.0f,
                11,
                0,
                0xFFB8B0A0,
                0f,
                0f);
        b.set(
                NATURAL_LEAVES,
                BlockStateFlagBit.FOLIAGE_CANOPY.mask()
                        | BlockStateFlagBit.NATURAL_LEAVES.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                1,
                0.72f,
                20,
                0,
                0xFF48A030,
                0f,
                0f);
        b.set(
                PERSISTENT_LEAVES,
                BlockStateFlagBit.FOLIAGE_CANOPY.mask() | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                1,
                0.72f,
                20,
                0,
                0xFF48A030,
                0f,
                0f);
        b.set(
                VERTICAL_LOG,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.VERTICAL_LOG.mask(),
                0,
                0,
                1.0f,
                21,
                0,
                0xFF6B4F2E,
                0f,
                0f);
        b.set(
                GRASS_BLOCK,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask()
                        | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask(),
                0,
                0,
                1.0f,
                30,
                31,
                0xFF5A9A32,
                0f,
                0f);
        b.set(
                TALL_GRASS_LOWER,
                BlockStateFlagBit.SURFACE_FLORA.mask()
                        | BlockStateFlagBit.MACRO_VERTICAL_RIBBON.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                2,
                0.45f,
                40,
                0,
                0xFFE6C83A,
                0.70f,
                1.0f);
        b.set(
                TALL_GRASS_UPPER,
                BlockStateFlagBit.SURFACE_FLORA.mask()
                        | BlockStateFlagBit.MACRO_VERTICAL_RIBBON.mask()
                        | BlockStateFlagBit.DOUBLE_PLANT_UPPER.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                2,
                0.45f,
                40,
                0,
                0xFFE6C83A,
                0.70f,
                1.0f);
        b.set(
                BAMBOO_STALK,
                BlockStateFlagBit.VERTICAL_COLUMN.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                1,
                0.35f,
                50,
                0,
                0xFF5FA028,
                0f,
                0f);
        b.set(
                LANTERN,
                BlockStateFlagBit.CUTOUT.mask() | BlockStateFlagBit.EMISSIVE_RENDERING.mask(),
                15,
                0,
                0.20f,
                60,
                0,
                0xFFFFD866,
                0f,
                0f);
        return b.build();
    }

    private static VoxelSectionSnapshot buildSnapshot(int sx, int sy, int sz, int[] centerBlocks) {
        int[] blocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    blocks[VoxelSectionSnapshot.index(x, y, z)] =
                            centerBlocks[(y << 8) | (z << 4) | x];
                }
            }
        }
        return new VoxelSectionSnapshot(sx, sy, sz, 1L, 1L, false, blocks, light, biomes);
    }

    @Test
    void oneMeterCastleWallAndStructureVoteSurviveLod1ThroughLod4WithExactSkylineDrop4() {
        BlockStateDescriptorTable desc = buildDescriptors();
        int[] blocks = new int[4096];
        // Build a 1m-thick stone-brick castle curtain wall at z=8 spanning x=0..15, y=0..11 (12m
        // tall)
        // plus a 1m x 1m spire tip reaching y=14 at (x=8, z=8), surrounded by grass ground at y=0.
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                blocks[(z << 4) | x] = GRASS_BLOCK;
            }
        }
        for (int y = 1; y <= 11; y++) {
            for (int x = 0; x < 16; x++) {
                blocks[(y << 8) | (8 << 4) | x] = CASTLE_BRICK;
            }
        }
        // 1m spire rising to y=14 (drop = 15 - 14 = 1m at LOD 4!)
        blocks[(12 << 8) | (8 << 4) | 8] = CASTLE_BRICK;
        blocks[(13 << 8) | (8 << 4) | 8] = CASTLE_BRICK;
        blocks[(14 << 8) | (8 << 4) | 8] = CASTLE_BRICK;
        VoxelSectionSnapshot snap = buildSnapshot(0, 4, 0, blocks);

        MacroCellAggregator.MacroCellGridSoa lod1 =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroCellAggregator.MacroCellGridSoa lod2 = PorterDuffPyramidRollup.rollup2x2x2(lod1, 2);
        MacroCellAggregator.MacroCellGridSoa lod3 = PorterDuffPyramidRollup.rollup2x2x2(lod2, 3);
        MacroCellAggregator.MacroCellGridSoa lod4 = PorterDuffPyramidRollup.rollup2x2x2(lod3, 4);

        assertEquals(1, lod4.cellsPerAxis);
        assertEquals(16, lod4.cellDim);
        assertTrue(lod4.isSolid(0), "1m castle wall must survive Porter-Duff rollup through LOD 4");
        assertTrue(
                lod4.isStructure(0),
                "Structure 2.5x vote boost must preserve castle brick at LOD 4");
        assertEquals(
                11,
                lod4.faceMat(0, 2),
                "Castle brick material (11) must beat grass ground via 2.5x structure vote");
        assertEquals(
                1,
                lod4.topDrop4(0),
                "Skyline h_max=14 in 16m LOD 4 cell must encode exact topDrop4=1m (15 - 14)");

        // Verify Porter-Duff Over identity directly: 1m wall -> alphaZ = 1.0 even after rolling up
        // 4 layers.
        assertEquals(1.0f, PorterDuffPyramidRollup.porterDuffOver(1.0f, 0.0f), 1e-6f);
        assertEquals(0.75f, PorterDuffPyramidRollup.porterDuffOver(0.5f, 0.5f), 1e-6f);
    }

    @Test
    void revisedK1NaturalCanopyBeatsThinTrunksWhilePreservingLogCabinsAnd2x2JungleTrunks() {
        BlockStateDescriptorTable desc = buildDescriptors();
        assertEquals(0.22f, MacroVoxelDownsampler.canopyThresholdForLod(1), 1e-6f);
        assertEquals(0.18f, MacroVoxelDownsampler.canopyThresholdForLod(2), 1e-6f);
        assertEquals(0.14f, MacroVoxelDownsampler.canopyThresholdForLod(3), 1e-6f);
        assertEquals(0.10f, MacroVoxelDownsampler.canopyThresholdForLod(4), 1e-6f);

        // Case A: 1x1 oak trunk touching section boundary (y=0..3) surrounded by natural leaves at
        // LOD 2 (4^3).
        // logFillY = 4/64 = 0.0625 < 4^-1.5 (0.125) -> Revised K1 MUST choose canopy even on
        // boundary!
        int n2 = 4;
        int[] oakTree = new int[n2 * n2 * n2];
        for (int y = 0; y < n2; y++) {
            oakTree[y * 16 + 0] = VERTICAL_LOG; // 1x1 trunk on boundary (x=0,z=0)
            oakTree[y * 16 + 1] = NATURAL_LEAVES;
            oakTree[y * 16 + 4] = NATURAL_LEAVES;
        }
        MacroVoxelDownsampler.MacroCell oakRes =
                MacroCellAggregator.downsampleCell(
                        oakTree,
                        null,
                        n2,
                        2,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertTrue(oakRes.solid());
        assertEquals(
                20,
                oakRes.materialId(),
                "1x1 vertical trunk inside natural canopy must yield to foliage canopy under Revised K1");

        // Case B: 1-thick log cabin wall (4x4 = 16 logs in 4^3 -> logFillY = 0.25 >= 0.125) with
        // natural leaves nearby
        // MUST stay solid log through LOD 4!
        int[] cabinWallLod2 = new int[n2 * n2 * n2];
        for (int y = 0; y < n2; y++) {
            for (int x = 0; x < n2; x++) {
                cabinWallLod2[y * 16 + x] = VERTICAL_LOG; // z=0 wall
                cabinWallLod2[y * 16 + 4 + x] = NATURAL_LEAVES;
            }
        }
        MacroVoxelDownsampler.MacroCell cabinRes2 =
                MacroCellAggregator.downsampleCell(
                        cabinWallLod2,
                        null,
                        n2,
                        2,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertEquals(
                21, cabinRes2.materialId(), "1-thick log cabin wall must survive as log at LOD 2");

        int n4 = 16;
        int[] cabinWallLod4 = new int[n4 * n4 * n4];
        for (int y = 0; y < n4; y++) {
            for (int x = 0; x < n4; x++) {
                cabinWallLod4[(y * 16) * 16 + x] =
                        VERTICAL_LOG; // 256/4096 = 0.0625 >= 16^-1.5 (0.015625)
                cabinWallLod4[(y * 16 + 1) * 16 + x] = NATURAL_LEAVES;
            }
        }
        MacroVoxelDownsampler.MacroCell cabinRes4 =
                MacroCellAggregator.downsampleCell(
                        cabinWallLod4,
                        null,
                        n4,
                        4,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertEquals(
                21,
                cabinRes4.materialId(),
                "1-thick log cabin wall must survive as log through LOD 4");

        // Case C: 2x2 jungle trunk at LOD 3 (8^3 = 512, logs = 32 -> 0.0625 >= 8^-1.5 = 0.0442)
        // MUST survive!
        int n3 = 8;
        int[] jungleLod3 = new int[n3 * n3 * n3];
        for (int y = 0; y < n3; y++) {
            for (int z = 0; z < 2; z++) {
                for (int x = 0; x < 2; x++) {
                    jungleLod3[(y * n3 + z) * n3 + x] = VERTICAL_LOG;
                }
            }
            for (int x = 2; x < 6; x++) {
                jungleLod3[(y * n3 + 2) * n3 + x] = NATURAL_LEAVES;
            }
        }
        MacroVoxelDownsampler.MacroCell jungleRes3 =
                MacroCellAggregator.downsampleCell(
                        jungleLod3,
                        null,
                        n3,
                        3,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertEquals(
                21,
                jungleRes3.materialId(),
                "2x2 jungle trunk must survive through LOD 3 under Revised K1");

        // Case D: Player-placed persistent leaves (NATURAL_LEAVES=false) next to a 1x1 cabin post
        // NEVER trigger K1!
        int[] persistentDecor = new int[n2 * n2 * n2];
        for (int y = 0; y < n2; y++) {
            persistentDecor[y * 16 + 0] = VERTICAL_LOG;
            persistentDecor[y * 16 + 1] = PERSISTENT_LEAVES;
            persistentDecor[y * 16 + 4] = PERSISTENT_LEAVES;
        }
        // Place solid on boundary by evaluating through section snapshot so hasBoundarySolid = true
        int[] decorBlocks = new int[4096];
        for (int y = 0; y < 4; y++) {
            decorBlocks[(y << 8)] = VERTICAL_LOG;
            decorBlocks[(y << 8) | 1] = PERSISTENT_LEAVES;
            decorBlocks[(y << 8) | 16] = PERSISTENT_LEAVES;
        }
        VoxelSectionSnapshot decorSnap = buildSnapshot(0, 4, 0, decorBlocks);
        MacroCellAggregator.MacroCellGridSoa decorGrid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        decorSnap,
                        2,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertEquals(
                21,
                decorGrid.faceMat(decorGrid.index(0, 0, 0), 2),
                "Persistent player-placed leaves must never override boundary vertical logs");
    }

    @Test
    void revisedK4DirectionalCanopyAoTallGrassDedupBareStalkSuppressionDustPruningAndEmissiveMax() {
        BlockStateDescriptorTable desc = buildDescriptors();
        assertEquals(1.45f, MacroVoxelDownsampler.FLORA_SPLAT_KAPPA, 1e-6f);

        // 1. Directional canopy porosityAo2: DOWN=0, lower side=1, upper side=2, UP=3.
        int[] crownBlocks = new int[4096];
        for (int y = 2;
                y < 6;
                y++) { // two stacked LOD 1 canopy cells: my=1 (lower) and my=2 (upper)
            for (int z = 4; z < 6; z++) {
                for (int x = 4; x < 6; x++) {
                    crownBlocks[(y << 8) | (z << 4) | x] = NATURAL_LEAVES;
                }
            }
        }
        VoxelSectionSnapshot crownSnap = buildSnapshot(0, 4, 0, crownBlocks);
        MacroVoxelDownsampler.DownsampledSection crownOut =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        crownSnap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        boolean sawDown0 = false, sawLowerSide1 = false, sawUpperSide2 = false, sawUp3 = false;
        for (int i = 0; i < crownOut.quadCount(); i++) {
            int w0 = crownOut.packedVoxelQuads()[i * 2];
            int w1 = crownOut.packedVoxelQuads()[i * 2 + 1];
            int dir = QuadData.unpackDirectionDir(w0);
            int ao = (w1 >>> QuadData.POROSITY_AO2_SHIFT) & QuadData.POROSITY_AO2_MASK;
            int y = (w0 >>> 4) & 0xF;
            if (dir == QuadDirection.DOWN.dir() && ao == 0) sawDown0 = true;
            if (dir == QuadDirection.UP.dir() && ao == 3) sawUp3 = true;
            if (dir == QuadDirection.EAST.dir()
                    || dir == QuadDirection.WEST.dir()
                    || dir == QuadDirection.SOUTH.dir()
                    || dir == QuadDirection.NORTH.dir()) {
                if (y == 1 && ao == 1) sawLowerSide1 = true;
                if (y == 2 && ao == 2) sawUpperSide2 = true;
            }
            assertEquals(20, w1 & 0xFFFF);
        }
        assertTrue(sawDown0, "Canopy DOWN face must carry porosityAo2=0");
        assertTrue(
                sawLowerSide1,
                "Lower canopy side face (with canopy above) must carry porosityAo2=1");
        assertTrue(sawUpperSide2, "Upper canopy side face (crown rim) must carry porosityAo2=2");
        assertTrue(sawUp3, "Canopy UP face must carry porosityAo2=3");

        // 2. 2-block tall-grass single-column dedup: upper half in same (x,z) column must not
        // double-count flora!
        int n2 = 4;
        int[] singleLayerGrass = new int[n2 * n2 * n2];
        int[] doubleLayerGrass = new int[n2 * n2 * n2];
        for (int z = 0; z < n2; z++) {
            for (int x = 0; x < n2; x++) {
                singleLayerGrass[z * n2 + x] = GRASS_BLOCK;
                doubleLayerGrass[z * n2 + x] = GRASS_BLOCK;
                singleLayerGrass[16 + z * n2 + x] = TALL_GRASS_LOWER;
                doubleLayerGrass[16 + z * n2 + x] = TALL_GRASS_LOWER;
                doubleLayerGrass[32 + z * n2 + x] = TALL_GRASS_UPPER;
            }
        }
        MacroVoxelDownsampler.MacroCell singleFlora =
                MacroCellAggregator.downsampleCell(
                        singleLayerGrass,
                        null,
                        n2,
                        2,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroVoxelDownsampler.MacroCell doubleFlora =
                MacroCellAggregator.downsampleCell(
                        doubleLayerGrass,
                        null,
                        n2,
                        2,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertTrue(singleFlora.floraSplatted());
        assertEquals(
                singleFlora.topArgb(),
                doubleFlora.topArgb(),
                "DOUBLE_PLANT_UPPER in same column must be deduplicated instead of double-splatting");

        // 3. Bare VERTICAL_COLUMN stalks suppressed at LOD 3..4 (eliminating giant 8m/16m bamboo
        // blocks).
        int n3 = 8;
        int[] bambooOnly = new int[n3 * n3 * n3];
        for (int y = 0; y < n3; y++) {
            for (int i = 0; i < 12; i++) {
                bambooOnly[(y * n3 + (i / 4)) * n3 + (i % 4)] = BAMBOO_STALK;
            }
        }
        MacroVoxelDownsampler.MacroCell bambooLod3 =
                MacroCellAggregator.downsampleCell(
                        bambooOnly,
                        null,
                        n3,
                        3,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertFalse(
                bambooLod3.solid(), "Bare VERTICAL_COLUMN stalks must be suppressed at LOD 3..4");

        // 4. Isolated non-boundary/non-structure/non-emissive dust speck (fill < 0.06) pruned
        // cleanly.
        int[] dustCell = new int[n3 * n3 * n3];
        dustCell[(3 * n3 + 3) * n3 + 3] =
                STONE; // 1/512 = 0.002 < 0.06, alpha = 1/64 = 0.0156 < 0.12
        MacroVoxelDownsampler.MacroCell dustRes =
                MacroCellAggregator.downsampleCell(
                        dustCell,
                        null,
                        n3,
                        3,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertFalse(
                dustRes.solid(), "Isolated non-structure dust speck (<6% fill) must be suppressed");

        // 5. Night lights (emit >= 8) propagate via pure MAX all the way to LOD 4.
        int[] lanternBlocks = new int[4096];
        lanternBlocks[(7 << 8) | (7 << 4) | 7] = LANTERN;
        VoxelSectionSnapshot lanternSnap = buildSnapshot(0, 4, 0, lanternBlocks);
        MacroCellAggregator.MacroCellGridSoa l1 =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        lanternSnap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroCellAggregator.MacroCellGridSoa l2 = PorterDuffPyramidRollup.rollup2x2x2(l1, 2);
        MacroCellAggregator.MacroCellGridSoa l3 = PorterDuffPyramidRollup.rollup2x2x2(l2, 3);
        MacroCellAggregator.MacroCellGridSoa l4 = PorterDuffPyramidRollup.rollup2x2x2(l3, 4);
        assertEquals(
                15,
                l4.emittedLight(0),
                "Lantern emit=15 (>= 8) must propagate via pure MAX to LOD 4");
        assertEquals(15, l4.maxEmittedLight);
    }

    @Test
    void goal1GroundedSpirePrunesFloatingBorderSpecksAndGoal2CaveVolFillPreferFluid() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        b.set(
                STONE,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                0,
                0xFF7A7A7A,
                0f,
                0f);
        int waterId = 11;
        b.set(
                waterId,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                41,
                41,
                0,
                0xFF3F76E4,
                0f,
                0f);
        BlockStateDescriptorTable desc = b.build();

        // 1. GOAL-1: Isolated 1x1x1 floating stone speck touching section boundary (x=0, y=10, z=8)
        // must survive CE-1 at LOD 1 (watertight near seam) yet NEVER inflate into a 16m cube at
        // LOD 4,
        // whereas a grounded 1x1 vertical spire (y=0..15) MUST survive through LOD 4.
        int[] floatingSpeck = new int[4096];
        floatingSpeck[(10 << 8) | (8 << 4)] = STONE;
        VoxelSectionSnapshot speckSnap = buildSnapshot(0, 4, 0, floatingSpeck);
        MacroCellAggregator.MacroCellGridSoa speckL1 =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        speckSnap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertTrue(speckL1.isSolid(speckL1.index(0, 5, 4)), "Boundary speck keeps CE-1 LOD 1 seam");
        MacroCellAggregator.MacroCellGridSoa speckL2 =
                PorterDuffPyramidRollup.rollup2x2x2(speckL1, 2);
        MacroCellAggregator.MacroCellGridSoa speckL3 =
                PorterDuffPyramidRollup.rollup2x2x2(speckL2, 3);
        MacroCellAggregator.MacroCellGridSoa speckL4 =
                PorterDuffPyramidRollup.rollup2x2x2(speckL3, 4);
        assertFalse(
                speckL4.isSolid(0),
                "Isolated floating chunk-border speck must NOT promote into a 16m LOD 4 cube");

        int[] spireBlocks = new int[4096];
        for (int y = 0; y < 16; y++) {
            spireBlocks[(y << 8) | (8 << 4) | 8] = STONE;
        }
        VoxelSectionSnapshot spireSnap = buildSnapshot(0, 4, 0, spireBlocks);
        MacroCellAggregator.MacroCellGridSoa spireL1 =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        spireSnap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroCellAggregator.MacroCellGridSoa spireL2 =
                PorterDuffPyramidRollup.rollup2x2x2(spireL1, 2);
        MacroCellAggregator.MacroCellGridSoa spireL3 =
                PorterDuffPyramidRollup.rollup2x2x2(spireL2, 3);
        MacroCellAggregator.MacroCellGridSoa spireL4 =
                PorterDuffPyramidRollup.rollup2x2x2(spireL3, 4);
        assertTrue(
                spireL4.isSolid(0),
                "Grounded vertical stone spire must survive PorterDuff rollup to LOD 4");

        // 2. GOAL-2: Subterranean cavern with 42% wall fill (~0.42 >= 0.38..0.45) preserves walls
        // without sealing
        // open portal visibility (visibilityMask != NONE_VISIBLE when interior cavity remains
        // open).
        MacroCellAggregator.MacroCellGridSoa caveChild =
                new MacroCellAggregator.MacroCellGridSoa(512);
        caveChild.reset(1, 8, 2);
        for (int my = 0; my < 8; my++) {
            for (int mz = 0; mz < 8; mz++) {
                for (int mx = 0; mx < 8; mx++) {
                    if (my == 0 || my == 7 || (mx == 0 && mz < 4)) {
                        int ci = caveChild.index(mx, my, mz);
                        caveChild.setUniformMats(ci, 10, 10, 0);
                        float fill = (my == 0 || my == 7) ? 0.42f : 0.30f;
                        caveChild.setCellMetrics(
                                ci,
                                MacroCellAggregator.FLAG_SOLID
                                        | MacroCellAggregator.FLAG_TERRAIN_SOLID,
                                0xFFFFFFFF,
                                0xFFFFFFFF,
                                0xFF7A7A7A,
                                3,
                                0,
                                0,
                                0,
                                1.0f,
                                0.2f,
                                0f,
                                0f,
                                1.0f,
                                1.0f,
                                1.0f,
                                fill,
                                0.0f);
                    }
                }
            }
        }
        MacroCellAggregator.MacroCellGridSoa caveParent =
                PorterDuffPyramidRollup.rollup2x2x2(caveChild, 2);
        assertTrue(
                caveParent.isSolid(caveParent.index(0, 0, 0)),
                "Cavern floor with volFill=0.42 must survive");
        assertTrue(
                caveParent.visibilityMask != SectionVisibilityBuilder.NONE_VISIBLE,
                "Cavern with partial volFill=0.42 rock must NOT falsely seal visibilityMask portals");

        // 3. GOAL-2: Exposed-top preferFluid (fluidExposedToAir >= n) preserves 1m subterranean
        // rivers in 2m & 4m cells
        // even when surrounded by a wider stone floor (solidFillCount > fluid.samples).
        for (int lod : new int[] {1, 2}) {
            int n = 1 << lod;
            int[] riverCell = new int[n * n * n];
            for (int x = 0; x < n; x++) {
                for (int z = 0; z < n; z++) {
                    riverCell[z * n + x] =
                            (z == 0) ? waterId : STONE; // y=0: n river blocks, n*(n-1) stone floor
                }
            }
            MacroVoxelDownsampler.MacroCell river =
                    MacroCellAggregator.downsampleCell(
                            riverCell,
                            null,
                            n,
                            lod,
                            desc,
                            0xFF79C05A,
                            0xFF59AE30,
                            MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
            assertTrue(
                    river.isFluid(),
                    "Exposed-top 1m cave river (fluidExposedToAir="
                            + n
                            + ") must win preferFluid at LOD "
                            + lod
                            + " despite stone floor");
        }
    }
}
