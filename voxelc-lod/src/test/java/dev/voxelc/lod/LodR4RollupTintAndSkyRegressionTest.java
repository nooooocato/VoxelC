package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Red-first L0 regression tests for R4 Fix Part B in {@code voxelc-lod}:
 *
 * <ol>
 *   <li>Pure canopy and side-only {@code oak_leaves} nodes rolled {@code L1 -> L2 -> L3}: zero
 *       untinted grey leaves, green palette RGB preserved, never turned into dirt.
 *   <li>{@code grass_block} ({@code grass_block_top} + {@code grass_block_side} + {@code dirt}
 *       bottom/sidecar) rolled {@code L1 -> L2 -> L3}: zero untinted {@code grass_block_top} and
 *       zero {@code grass_block_side} stripes at {@code L2} &amp; {@code L3}.
 *   <li>Sunlit steep cliff (6 buried interior octants {@code sky=0} + 2 exposed outer cliff octants
 *       {@code sky=15}) rolled {@code L1 -> L2 -> L3} emits {@code sky=15} on exposed cliff walls,
 *       while an all-underground {@code sky=0} node remains strictly {@code sky=0}.
 *   <li>Unloaded horizontal edge gravel submerged beneath ocean water ({@code Y=49} under {@code
 *       Y=50..62} water, {@code sectionMaxSky=15}) stays dim ({@code sky <= 2}), while a dry sunlit
 *       cliff wall at the same unloaded edge stays bright ({@code sky >= 10}).
 * </ol>
 */
final class LodR4RollupTintAndSkyRegressionTest {

    private static final int STONE = 1;
    private static final int GRAVEL = 2;
    private static final int WATER = 3;

    private static final int MAT_DIRT = 11;
    private static final int MAT_GRASS_TOP = 12;
    private static final int MAT_GRASS_SIDE = 13;
    private static final int MAT_OAK_LEAVES = 14;
    private static final int MAT_STONE = 15;
    private static final int MAT_GRAVEL = 16;
    private static final int MAT_WATER = 17;

    private static final int GRASS_TINT = 0xFF79C05A;
    private static final int FOLIAGE_TINT = 0xFF59AE30;
    private static final int WATER_TINT = 0xFF3F76E4;

    private static BlockStateDescriptorTable buildOceanCliffDescriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        long solid = BlockStateFlagBit.FULL_OPAQUE_CUBE.mask();
        b.set(
                STONE,
                solid,
                0,
                0,
                1.0f,
                new int[] {MAT_STONE, MAT_STONE, MAT_STONE, MAT_STONE, MAT_STONE, MAT_STONE},
                0,
                0,
                0xFF7F7F7F,
                0f,
                0f,
                -1L);
        b.set(
                GRAVEL,
                solid,
                0,
                0,
                1.0f,
                new int[] {MAT_GRAVEL, MAT_GRAVEL, MAT_GRAVEL, MAT_GRAVEL, MAT_GRAVEL, MAT_GRAVEL},
                0,
                0,
                0xFF837E7A,
                0f,
                0f,
                -1L);
        b.set(
                WATER,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                new int[] {MAT_WATER, MAT_WATER, MAT_WATER, MAT_WATER, MAT_WATER, MAT_WATER},
                0x3F,
                0,
                0xFFB8B8B8,
                0f,
                0f,
                -1L);
        return b.build();
    }

    @Test
    void pureCanopyAndSideOnlyLeavesStayTintedGreenAndNeverBecomeDirtThroughLod3() {
        // Node A (pure canopy with ROLE_CANOPY sidecar, zero untinted solid quads, only tinted
        // oak_leaves):
        // Fill a 4x4x4 tree crown in cells x=2..5, y=2..5, z=2..5.
        long[] solid8 = new long[8];
        long[] optMask = new long[8];
        int[] optWords = new int[64];
        int wCursor = 0;
        for (int cy = 2; cy <= 5; cy++) {
            for (int cz = 2; cz <= 5; cz++) {
                for (int cx = 2; cx <= 5; cx++) {
                    long bit = 1L << ((cz << 3) | cx);
                    solid8[cy] |= bit;
                    optMask[cy] |= bit;
                    optWords[wCursor++] =
                            VolumetricSidecar.packCellOpticalWord4B(
                                    14, 14, 14, 14, 0, 0, VolumetricSidecar.ROLE_CANOPY);
                }
            }
        }
        byte[] canopySidecar =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                solid8, new long[0], 0L, 0L, optMask, optWords, false));

        // Only UP and EAST faces of the crown are stamped with quads (leaving
        // interior/WEST/NORTH/SOUTH/DOWN to sidecar).
        int[] canopyQuads = {
            QuadData.packWord0Raw(2, 5, 2, 4, 4, QuadDirection.UP.dir(), 0xF0, true),
            QuadData.packWord1Raw(MAT_OAK_LEAVES, false, false, 0, 3, 1),
            QuadData.packWord0Raw(5, 2, 2, 4, 4, QuadDirection.EAST.dir(), 0xF0, true),
            QuadData.packWord1Raw(MAT_OAK_LEAVES, false, false, 0, 2, 1)
        };
        int[] canopyPal = {0xFFFFFFFF, FOLIAGE_TINT};
        VclodV5Codec.PageNodeEntry pureCanopyNode =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 5, 0),
                        (byte) 1,
                        (byte) 0x00,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 80,
                        (short) 95,
                        canopyQuads,
                        new int[0],
                        canopyPal,
                        canopySidecar,
                        false);

        // Node B: side-only oak_leaves L1 node (no sidecar, ONLY EAST tinted oak_leaves quads).
        int[] sideOnlyQuads = {
            QuadData.packWord0Raw(3, 2, 2, 4, 4, QuadDirection.EAST.dir(), 0xF0, true),
            QuadData.packWord1Raw(MAT_OAK_LEAVES, false, false, 0, 2, 1)
        };
        VclodV5Codec.PageNodeEntry sideOnlyLeafNode =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 1, 5, 0),
                        (byte) 1,
                        (byte) 0x00,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 80,
                        (short) 95,
                        sideOnlyQuads,
                        new int[0],
                        canopyPal,
                        new byte[0],
                        false);

        // Sibling ground node below (sy=4) containing untinted MAT_DIRT so groupCleanSolid ==
        // MAT_DIRT!
        long[] groundSolid = new long[8];
        Arrays.fill(groundSolid, 0, 4, ~0L);
        byte[] groundSidecar =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                groundSolid, new long[0], 0L, 0L, new long[8], new int[0], false));
        int[] dirtQuads = {
            QuadData.packWord0Raw(0, 0, 0, 8, 8, QuadDirection.DOWN.dir(), 0x00, false),
            QuadData.packWord1Raw(MAT_DIRT, false, false, 0, 3, 0)
        };
        VclodV5Codec.PageNodeEntry groundNode =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0x0F,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        dirtQuads,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        groundSidecar,
                        false);

        // Case 1: Pure canopy + side-only leaves rolled up with sibling ground node
        // (groupCleanSolid = MAT_DIRT).
        List<VclodV5Codec.PageNodeEntry> l2WithGround =
                VclodV5Codec.rollupLodLevel(
                        List.of(pureCanopyNode, sideOnlyLeafNode, groundNode), 2);
        assertEquals(1, l2WithGround.size());
        assertAllLeavesTintedGreenAndUpperCanopyNotDirt(
                l2WithGround.getFirst(), 4, "L2 with ground");

        List<VclodV5Codec.PageNodeEntry> l3WithGround =
                VclodV5Codec.rollupLodLevel(l2WithGround, 3);
        assertEquals(1, l3WithGround.size());
        // At L3 (shift=3, ny=0 covering Y=0..127 at 8m/cell), ground (sy=4, Y=64..79) sits at
        // y=8..9
        // and canopy (sy=5, Y=80..95) sits at y=10..11.
        assertAllLeavesTintedGreenAndUpperCanopyNotDirt(
                l3WithGround.getFirst(), 10, "L3 with ground");

        // Case 2: Standalone pure canopy + side-only leaves (no dirt anywhere in group -> tinted
        // fallback path).
        List<VclodV5Codec.PageNodeEntry> l2Pure =
                VclodV5Codec.rollupLodLevel(List.of(pureCanopyNode, sideOnlyLeafNode), 2);
        assertEquals(1, l2Pure.size());
        assertAllLeavesTintedGreenAndUpperCanopyNotDirt(l2Pure.getFirst(), 0, "L2 pure canopy");

        List<VclodV5Codec.PageNodeEntry> l3Pure = VclodV5Codec.rollupLodLevel(l2Pure, 3);
        assertEquals(1, l3Pure.size());
        assertAllLeavesTintedGreenAndUpperCanopyNotDirt(l3Pure.getFirst(), 0, "L3 pure canopy");
    }

    private static void assertAllLeavesTintedGreenAndUpperCanopyNotDirt(
            VclodV5Codec.PageNodeEntry node, int canopyMinY, String label) {
        int[] vq = node.packedVoxelQuads();
        int[] pal = node.localBiomePalette();
        int leafCount = 0;
        for (int q = 0; q + 1 < vq.length; q += 2) {
            QuadData qd = QuadData.unpack(vq[q], vq[q + 1]);
            if (qd.y() >= canopyMinY) {
                assertNotEquals(
                        MAT_DIRT,
                        qd.materialId(),
                        label + ": canopy cell must NEVER be turned into dirt: " + qd);
            }
            if (qd.materialId() == MAT_OAK_LEAVES) {
                leafCount++;
                assertTrue(
                        qd.biomeTint(),
                        label + ": oak_leaves quad MUST have FLAG_BIOME_TINT set: " + qd);
                assertTrue(
                        qd.biomeColorIdx() > 0 && qd.biomeColorIdx() < pal.length,
                        label
                                + ": oak_leaves quad MUST reference non-zero green palette slot: "
                                + qd);
                assertEquals(
                        FOLIAGE_TINT,
                        pal[qd.biomeColorIdx()],
                        label
                                + ": oak_leaves quad palette RGB must be green foliage tint, not white: "
                                + qd);
            }
        }
        assertTrue(leafCount > 0, label + ": expected surviving oak_leaves quads");
    }

    @Test
    void grassBlockRollsUpThroughLod3WithZeroUntintedGrassTopsAndZeroStripedGrassSides() {
        // Real-world terraced grass_block geometry in L1:
        // - Lower terrace at y=0..2 (so y=2 sits in oy=0 of the second L2 row y=2..3, with air at
        // y=3!):
        //   At y=2, sidecar holds solid dirt, UP = MAT_GRASS_TOP (tinted), EAST = MAT_GRASS_SIDE
        // (tinted).
        //   When stampHydratedQuadCell wrongly calls setUniformMats, y=2 gets DOWN = MAT_GRASS_SIDE
        // (or
        //   untinted MAT_GRASS_TOP on sides!), causing BOTH untinted grass_block_top AND striped
        // grass_block_side at L2/L3!
        // - Upper terrace at y=0..3 on x=0..3: y=3 has UP = MAT_GRASS_TOP + sides = MAT_GRASS_SIDE.
        long[] solid8 = new long[8];
        Arrays.fill(solid8, 0, 3, ~0L); // y=0..2 full solid
        long westHalf = 0L;
        for (int cz = 0; cz < 8; cz++) {
            for (int cx = 0; cx < 4; cx++) {
                westHalf |= 1L << ((cz << 3) | cx);
            }
        }
        solid8[3] =
                westHalf; // y=3 solid only on x=0..3, leaving y=2 exposed on x=4..7 (oy=0 terrace!)
        byte[] sidecar =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                solid8, new long[0], 0L, 0L, new long[8], new int[0], false));

        int[] quads = {
            // Lower terrace y=2 (x=4..7): EAST grass_block_side stamped FIRST, then UP
            // grass_block_top!
            QuadData.packWord0Raw(7, 2, 0, 8, 1, QuadDirection.EAST.dir(), 0xF0, true),
            QuadData.packWord1Raw(MAT_GRASS_SIDE, false, false, 0, 3, 1),
            QuadData.packWord0Raw(4, 2, 0, 4, 8, QuadDirection.UP.dir(), 0xF0, true),
            QuadData.packWord1Raw(MAT_GRASS_TOP, false, false, 0, 3, 1),
            // Upper terrace y=3 (x=0..3): UP grass_block_top + all 4 cardinal grass_block_side
            // quads
            QuadData.packWord0Raw(0, 3, 0, 4, 8, QuadDirection.UP.dir(), 0xF0, true),
            QuadData.packWord1Raw(MAT_GRASS_TOP, false, false, 0, 3, 1),
            QuadData.packWord0Raw(3, 3, 0, 8, 1, QuadDirection.EAST.dir(), 0xF0, true),
            QuadData.packWord1Raw(MAT_GRASS_SIDE, false, false, 0, 3, 1),
            QuadData.packWord0Raw(0, 3, 0, 8, 1, QuadDirection.WEST.dir(), 0xF0, true),
            QuadData.packWord1Raw(MAT_GRASS_SIDE, false, false, 0, 3, 1),
            QuadData.packWord0Raw(0, 3, 7, 4, 1, QuadDirection.SOUTH.dir(), 0xF0, true),
            QuadData.packWord1Raw(MAT_GRASS_SIDE, false, false, 0, 3, 1),
            QuadData.packWord0Raw(0, 3, 0, 4, 1, QuadDirection.NORTH.dir(), 0xF0, true),
            QuadData.packWord1Raw(MAT_GRASS_SIDE, false, false, 0, 3, 1),
            // Dirt bottom & lower sides
            QuadData.packWord0Raw(0, 0, 0, 8, 8, QuadDirection.DOWN.dir(), 0x00, false),
            QuadData.packWord1Raw(MAT_DIRT, false, false, 0, 3, 0),
            QuadData.packWord0Raw(7, 0, 0, 8, 2, QuadDirection.EAST.dir(), 0xF0, false),
            QuadData.packWord1Raw(MAT_DIRT, false, false, 0, 3, 0)
        };
        int[] pal = {0xFFFFFFFF, GRASS_TINT};

        VclodV5Codec.PageNodeEntry l1 =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0x00,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        quads,
                        new int[0],
                        pal,
                        sidecar,
                        false);

        List<VclodV5Codec.PageNodeEntry> l2Nodes = VclodV5Codec.rollupLodLevel(List.of(l1), 2);
        assertEquals(1, l2Nodes.size());
        assertGrassBlockCleanAtLod2Plus(l2Nodes.getFirst(), "L2");

        List<VclodV5Codec.PageNodeEntry> l3Nodes = VclodV5Codec.rollupLodLevel(l2Nodes, 3);
        assertEquals(1, l3Nodes.size());
        assertGrassBlockCleanAtLod2Plus(l3Nodes.getFirst(), "L3");
    }

    private static void assertGrassBlockCleanAtLod2Plus(
            VclodV5Codec.PageNodeEntry node, String label) {
        int[] vq = node.packedVoxelQuads();
        int[] pal = node.localBiomePalette();
        int grassTopCount = 0;
        int dirtSideCount = 0;
        for (int q = 0; q + 1 < vq.length; q += 2) {
            QuadData qd = QuadData.unpack(vq[q], vq[q + 1]);
            assertNotEquals(
                    MAT_GRASS_SIDE,
                    qd.materialId(),
                    label + ": zero striped grass_block_side quads may survive at L2+: " + qd);
            if (qd.materialId() == MAT_GRASS_TOP) {
                grassTopCount++;
                assertTrue(
                        qd.biomeTint(), label + ": grass_block_top MUST stay biome-tinted: " + qd);
                assertEquals(
                        GRASS_TINT,
                        pal[qd.biomeColorIdx()],
                        label + ": grass_block_top MUST keep green grass tint: " + qd);
            }
            if (qd.materialId() == MAT_DIRT
                    && qd.direction() != QuadDirection.UP
                    && qd.direction() != QuadDirection.DOWN) {
                dirtSideCount++;
            }
        }
        assertTrue(grassTopCount > 0, label + ": expected surviving tinted grass_block_top quads");
        assertTrue(dirtSideCount > 0, label + ": expected clean dirt horizontal side quads");
    }

    @Test
    void sunlitSteepCliffRetainsFullSky15WhileBuriedUndergroundNodeStaysSky0ThroughLod3() {
        // Steep cliff L1 node (full 8x8x8 solid stone in sidecar):
        // On outer EAST cliff boundary x=7 (px=3 in L2, x in {6,7}):
        // - For every 2x2x2 octant group (x in {6,7}, y in {2j,2j+1}, z in {2k,2k+1}):
        //   * 6 octants are buried interior (x=6, y=2j..2j+1, z=2k..2k+1 [4] + x=7, y=2j..2j+1,
        // z=2k [2]
        //     occluded by an adjacent ridge) with NO quad (skyVis=0.0f from sidecar!)
        //   * 2 octants (x=7, y=2j..2j+1, z=2k+1) are exposed outer cliff with EAST quad at sky=15!
        long[] cliffSolid = new long[8];
        Arrays.fill(cliffSolid, ~0L);
        byte[] cliffSidecar =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                cliffSolid, new long[0], 0L, 0L, new long[8], new int[0], false));

        // Exposed sunlit EAST cliff strips at x=7 on odd z={1,3,5,7} (exactly 2 of 8 octants per L2
        // cell!).
        int[] cliffQuads = {
            QuadData.packWord0Raw(7, 0, 1, 1, 8, QuadDirection.EAST.dir(), 0xF0, false),
            QuadData.packWord1Raw(MAT_STONE, false, false, 0, 3, 0),
            QuadData.packWord0Raw(7, 0, 3, 1, 8, QuadDirection.EAST.dir(), 0xF0, false),
            QuadData.packWord1Raw(MAT_STONE, false, false, 0, 3, 0),
            QuadData.packWord0Raw(7, 0, 5, 1, 8, QuadDirection.EAST.dir(), 0xF0, false),
            QuadData.packWord1Raw(MAT_STONE, false, false, 0, 3, 0),
            QuadData.packWord0Raw(7, 0, 7, 1, 8, QuadDirection.EAST.dir(), 0xF0, false),
            QuadData.packWord1Raw(MAT_STONE, false, false, 0, 3, 0)
        };
        VclodV5Codec.PageNodeEntry cliffL1 =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0x00,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        cliffQuads,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        cliffSidecar,
                        false);

        List<VclodV5Codec.PageNodeEntry> cliffL2 = VclodV5Codec.rollupLodLevel(List.of(cliffL1), 2);
        assertEquals(1, cliffL2.size());
        assertExposedEastCliffSky15(cliffL2.getFirst(), "L2 cliff");

        List<VclodV5Codec.PageNodeEntry> cliffL3 = VclodV5Codec.rollupLodLevel(cliffL2, 3);
        assertEquals(1, cliffL3.size());
        assertExposedEastCliffSky15(cliffL3.getFirst(), "L3 cliff");

        // All-underground node with sky=0 cave quad must remain strictly sky=0 across L1 -> L2 ->
        // L3.
        int[] undergroundQuads = {
            QuadData.packWord0Raw(7, 0, 1, 1, 8, QuadDirection.EAST.dir(), 0x00, false),
            QuadData.packWord1Raw(MAT_STONE, false, false, 0, 3, 0)
        };
        VclodV5Codec.PageNodeEntry caveL1 =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, -3, 0),
                        (byte) 1,
                        (byte) 0x00,
                        (byte) 0x00,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) -48,
                        (short) -33,
                        undergroundQuads,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        cliffSidecar,
                        false);

        List<VclodV5Codec.PageNodeEntry> caveL2 = VclodV5Codec.rollupLodLevel(List.of(caveL1), 2);
        assertEquals(1, caveL2.size());
        assertAllQuadsSkyZero(caveL2.getFirst(), "L2 underground");

        List<VclodV5Codec.PageNodeEntry> caveL3 = VclodV5Codec.rollupLodLevel(caveL2, 3);
        assertEquals(1, caveL3.size());
        assertAllQuadsSkyZero(caveL3.getFirst(), "L3 underground");
    }

    private static void assertExposedEastCliffSky15(VclodV5Codec.PageNodeEntry node, String label) {
        int[] vq = node.packedVoxelQuads();
        boolean sawEastCliff = false;
        for (int q = 0; q + 1 < vq.length; q += 2) {
            QuadData qd = QuadData.unpack(vq[q], vq[q + 1]);
            if (qd.direction() == QuadDirection.EAST) {
                sawEastCliff = true;
                assertEquals(
                        15,
                        QuadData.unpackMacroSky4(vq[q]),
                        label
                                + ": sunlit vertical EAST cliff wall must emit sky == 15 (not pitch-black 0): "
                                + qd);
            }
        }
        assertTrue(sawEastCliff, label + ": expected surviving EAST cliff quad");
    }

    private static void assertAllQuadsSkyZero(VclodV5Codec.PageNodeEntry node, String label) {
        int[] vq = node.packedVoxelQuads();
        assertTrue(vq.length >= 2, label + ": expected underground quads");
        for (int q = 0; q + 1 < vq.length; q += 2) {
            assertEquals(
                    0,
                    QuadData.unpackMacroSky4(vq[q]),
                    label
                            + ": all-underground node must stay strictly sky == 0: "
                            + QuadData.unpack(vq[q], vq[q + 1]));
        }
    }

    @Test
    void unloadedHorizontalEdgeSubmergedGravelStaysDimWhileDrySunlitCliffEdgeStaysBright() {
        BlockStateDescriptorTable desc = buildOceanCliffDescriptors();
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];

        // Section sy=3 (world Y=48..63), EAST (+X) neighbor UNLOADED (residentMask bit 0 = 0).
        // - z=0..7: Ocean seabed: gravel at y=0..1 (Y=48..49) submerged beneath water at y=2..14
        // (Y=50..62),
        //   air at y=15 (Y=63, sky=15 -> sectionMaxSky() == 15!).
        // - z=8..15: Dry sunlit cliff: solid stone at y=0..7 (Y=48..55), air at y=8..15 (sky=15).
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                if (z < 8) {
                    for (int y = 0; y <= 1; y++) {
                        states[VoxelSectionSnapshot.index(x, y, z)] = GRAVEL;
                        light[VoxelSectionSnapshot.index(x, y, z)] = 0x00;
                    }
                    for (int y = 2; y <= 14; y++) {
                        states[VoxelSectionSnapshot.index(x, y, z)] = WATER;
                        // Realistic deep-ocean sky attenuation: sky=0 at y=2..3, climbing up to
                        // sky=14 at y=14.
                        int waterSky = Math.max(0, y - 3);
                        light[VoxelSectionSnapshot.index(x, y, z)] =
                                (byte) ((waterSky << 4) & 0xF0);
                    }
                    light[VoxelSectionSnapshot.index(x, 15, z)] = (byte) 0xF0;
                    light[VoxelSectionSnapshot.index(x, 16, z)] = (byte) 0xF0;
                } else {
                    for (int y = 0; y <= 7; y++) {
                        states[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                        light[VoxelSectionSnapshot.index(x, y, z)] = 0x00;
                    }
                    for (int y = 8; y <= 16; y++) {
                        light[VoxelSectionSnapshot.index(x, y, z)] = (byte) 0xF0;
                    }
                }
            }
        }
        int residentMask = 0x3F & ~(1 << QuadDirection.EAST.dir());
        VoxelSectionSnapshot snap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        residentMask,
                        true,
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);

        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);

        boolean sawSubmergedGravelEast = false;
        boolean sawDryCliffEast = false;
        int[] vq = lod1.packedVoxelQuads();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            QuadData qd = QuadData.unpack(vq[q], vq[q + 1]);
            if (qd.direction() != QuadDirection.EAST || qd.x() != 7) {
                continue;
            }
            int sky = QuadData.unpackMacroSky4(vq[q]);
            if (qd.materialId() == MAT_GRAVEL) {
                sawSubmergedGravelEast = true;
                assertTrue(
                        sky <= 2,
                        "Submerged unloaded-edge gravel beneath ocean water must stay dim (sky <= 2), got sky="
                                + sky
                                + " on "
                                + qd);
            } else if (qd.materialId() == MAT_STONE && qd.y() == 0) {
                sawDryCliffEast = true;
                assertTrue(
                        sky >= 10,
                        "Dry sunlit cliff wall at unloaded edge must stay bright (sky >= 10), got sky="
                                + sky
                                + " on "
                                + qd);
            }
        }
        assertTrue(sawSubmergedGravelEast, "Expected unloaded-edge EAST gravel quad");
        assertTrue(sawDryCliffEast, "Expected unloaded-edge EAST dry cliff quad at y=0");
    }
}
