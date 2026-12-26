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
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Property & contract tests for Phase 3 ({@code U1c}) {@link CompiledLodPolicyTable},
 * CE-1/CE-2/CE-4 watertight {@code LOD 0 <-> LOD 1} culling & skirts, and {@code LOD 1} {@code
 * C(6,2)} SWAR {@code visibilityMask} ({@code FR-3}).
 */
class WatertightSeamPropertyTest {

    private static final int STONE = 1;
    private static final int GRASS = 2;
    private static final int WATER = 3;
    private static final int LEAVES = 4;

    private static BlockStateDescriptorTable descriptorTable() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        b.set(
                STONE,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0,
                0xFF888888,
                0f,
                0f);
        b.set(
                GRASS,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask()
                        | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask(),
                0,
                0,
                1.0f,
                12,
                13,
                0,
                0xFF909090,
                0f,
                0f);
        b.set(
                WATER,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                11,
                11,
                0,
                0xFFB8B8B8,
                0f,
                0f);
        b.set(
                LEAVES,
                BlockStateFlagBit.FOLIAGE_CANOPY.mask() | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.65f,
                14,
                14,
                0,
                0xFF77AA55,
                0f,
                0f);
        return b.build();
    }

    @Test
    void compiledLodPolicyTableExposesEightRowsWithOnlyLod0AndLod1ActiveInU1() {
        CompiledLodPolicyTable policy = CompiledLodPolicyTable.u1Default();
        assertEquals(8, policy.tierCount());
        assertEquals(1, policy.maxActiveLod());

        CompiledLodPolicyTable.TierPolicy r0 = policy.tier(0);
        assertEquals(CompiledLodPolicyTable.LodTier.LOD0, r0.tier());
        assertTrue(r0.activeInRuntime());
        assertEquals(CompiledLodPolicyTable.Representation.LIVE_HYBRID, r0.representation());
        assertEquals(0, r0.nodeShift());
        assertEquals(1, r0.cellDimMeters());

        CompiledLodPolicyTable.TierPolicy r1 = policy.tier(1);
        assertEquals(CompiledLodPolicyTable.LodTier.LOD1, r1.tier());
        assertTrue(r1.activeInRuntime());
        assertEquals(CompiledLodPolicyTable.Representation.BAKED_VOXEL, r1.representation());
        assertEquals(0, r1.nodeShift());
        assertEquals(2, r1.cellDimMeters());

        for (int lod = 2; lod < 8; lod++) {
            assertFalse(
                    policy.tier(lod).activeInRuntime(),
                    "LOD " + lod + " must remain inactive in U1");
        }
    }

    @Test
    void boundaryThinSolidOverhangSurvivesBelowQuarterFillAndSuppressesFluidInsetOnSixFaces() {
        BlockStateDescriptorTable table = descriptorTable();
        Random rng = new Random(0x5EED_C0DE_1L);
        byte[] skyLit = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(skyLit, (byte) 0xF0);

        for (int face = 0; face < 6; face++) {
            int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
            int bx = (face == 0) ? 15 : (face == 1 ? 0 : 8);
            int by = (face == 2) ? 15 : (face == 3 ? 0 : 8);
            int bz = (face == 4) ? 15 : (face == 5 ? 0 : 8);
            // Single 1x1x1 solid voxel touching the outer boundary slice -> solidFill = 1/8 = 0.125
            // < 0.25!
            states[VoxelSectionSnapshot.index(bx, by, bz)] = STONE;
            // Fill the opposite interior voxel of the same macro cell with leaves to test
            // winner-channel clamping.
            int ox = bx ^ 1;
            int oy = by ^ 1;
            int oz = bz ^ 1;
            if ((face == 2 && by == 15) || (face != 2 && face != 3)) {
                states[VoxelSectionSnapshot.index(ox, oy, oz)] = LEAVES;
            }
            VoxelSectionSnapshot snap =
                    VoxelSectionSnapshot.withNeighborOctants(
                            0,
                            4,
                            0,
                            1L,
                            1L,
                            false,
                            0x3F,
                            true,
                            states,
                            skyLit,
                            new int[VoxelSectionSnapshot.HALO_VOLUME],
                            new int[6]);
            MacroVoxelDownsampler.DownsampledSection sec =
                    MacroVoxelDownsampler.downsampleSectionSnapshot(snap, 1, table, 0xFF45B040);
            assertTrue(
                    hasQuadInDirection(sec, QuadDirection.values()[face]),
                    "CE-1 boundary thin solid touching face "
                            + face
                            + " must survive with < 0.25 solidFill");
        }

        // Mixed boundary cell with water at y=0 and solid anchor at y=1 -> effectiveMaxY=1 and
        // fluidInset suppressed!
        int[] halo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int trial = 0; trial < 10; trial++) {
            Arrays.fill(halo, 0);
            int mz = rng.nextInt(8);
            halo[VoxelSectionSnapshot.index(15, 14, mz * 2)] = WATER;
            halo[VoxelSectionSnapshot.index(15, 15, mz * 2)] = STONE;
            VoxelSectionSnapshot mixedSnap =
                    VoxelSectionSnapshot.withNeighborOctants(
                            0,
                            4,
                            0,
                            1L,
                            1L,
                            false,
                            0x3F,
                            true,
                            halo,
                            skyLit,
                            new int[VoxelSectionSnapshot.HALO_VOLUME],
                            new int[6]);
            MacroCellAggregator.MacroCellGridSoa grid =
                    MacroCellAggregator.buildGridSoaIntoScratch(
                            mixedSnap,
                            1,
                            table,
                            0xFF45B040,
                            0xFF2D8A2E,
                            MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
            int idx = grid.index(7, 7, mz);
            assertTrue(grid.isSolid(idx));
            assertEquals(
                    0,
                    grid.topDrop4(idx),
                    "Boundary cell with maxBoundarySolidY >= effectiveMaxY must clamp topDrop=0 and disable fluidInset");
        }
    }

    @Test
    void sectionFloorAndUnloadedBordersEmitDownwardSkirtsAndRejectOneBlockHaloFalseCulling() {
        BlockStateDescriptorTable table = descriptorTable();
        byte[] skyLit = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(skyLit, (byte) 0xF0);

        // CE-2: Unloaded +X neighbor (residentCardinalMask = 0) with exposed cliff at my = 0 (v =
        // 0, Y=16*sy)
        int[] cliff = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 12; x < 16; x++) {
                for (int y = 0; y < 2; y++) {
                    cliff[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
        }
        VoxelSectionSnapshot floorCliffSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0,
                        true,
                        cliff,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection floorSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        floorCliffSnap, 1, table, 0xFF45B040);
        boolean sawFloorSkirtFlag = false;
        for (int i = 0; i < floorSec.quadCount(); i++) {
            int w0 = floorSec.packedVoxelQuads()[i * 2];
            int w1 = floorSec.packedVoxelQuads()[i * 2 + 1];
            QuadData q = QuadData.unpack(w0, w1);
            if (q.direction() == QuadDirection.EAST
                    && q.y() == 0
                    && (w1 & QuadData.FLAG_FLOOR_SKIRT_DOWN) != 0) {
                sawFloorSkirtFlag = true;
            }
        }
        assertTrue(
                sawFloorSkirtFlag,
                "CE-2: v=0 exposed outer rim on unloaded/resident border must emit downward floor skirt flag");

        // CE-4: 1-block thick stone wall in neighbor halo (x=16) with neighbor octantFullOpaque8 ==
        // 0 MUST NOT cull LOD 1!
        int[] haloWall = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 14; x < 17; x++) {
                    haloWall[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
        }
        VoxelSectionSnapshot partialNbSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        haloWall,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[] {0, 0, 0, 0, 0, 0});
        MacroVoxelDownsampler.DownsampledSection partialNbSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        partialNbSnap, 1, table, 0xFF45B040);
        assertTrue(
                hasQuadInDirection(partialNbSec, QuadDirection.EAST),
                "CE-4: neighbor octantFullOpaque8 == 0 must prevent 1-block halo culling of outer LOD 1 face");

        // When neighbor EAST has all 8 octants 100% opaque (0xFF), outer EAST solid faces ARE
        // culled!
        VoxelSectionSnapshot fullNbSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        haloWall,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[] {0xFF, 0, 0, 0, 0, 0});
        MacroVoxelDownsampler.DownsampledSection fullNbSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(fullNbSnap, 1, table, 0xFF45B040);
        assertFalse(
                hasQuadInDirection(fullNbSec, QuadDirection.EAST),
                "Neighbor with octantFullOpaque8 == 0xFF must cull outer EAST solid face");
    }

    @Test
    void lod1ComputesRealC62VisMaskAndDoesNotCullSeabedBelowWater() {
        BlockStateDescriptorTable table = descriptorTable();
        byte[] skyLit = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(skyLit, (byte) 0xF0);

        // Sealed opaque stone wall at x = 6..9 bisecting EAST and WEST open caves in LOD 1 (with
        // open floor/sky sealed)
        int[] caveStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int y = 0; y < 16; y++) {
                for (int x = 6; x < 10; x++) {
                    caveStates[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
        }
        VoxelSectionSnapshot wallSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        caveStates,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection wallSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(wallSnap, 1, table, 0xFF45B040);
        assertFalse(
                SectionVisibilityBuilder.canSeeThrough(wallSec.visibilityMask(), 0, 1),
                "LOD 1 solid central slab must compute C(6,2) SWAR visibilityMask blocking EAST<->WEST");

        // Water layer y=12..13 above stone seabed y=0..11 with air at y=14..16 (topHaloHasFluid =
        // false!)
        int[] pondStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 12; y++) {
                    pondStates[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
                for (int y = 12; y < 14; y++) {
                    pondStates[VoxelSectionSnapshot.index(x, y, z)] = WATER;
                }
            }
        }
        VoxelSectionSnapshot pondSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        pondStates,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection pondSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(pondSnap, 1, table, 0xFF45B040);
        int upQuads = 0;
        for (int i = 0; i < pondSec.quadCount(); i++) {
            QuadData q =
                    QuadData.unpack(
                            pondSec.packedVoxelQuads()[i * 2],
                            pondSec.packedVoxelQuads()[i * 2 + 1]);
            if (q.direction() == QuadDirection.UP) {
                upQuads++;
            }
        }
        assertTrue(
                upQuads >= 2,
                "Seabed UP face underneath LOD 1 water must NOT be culled when topHaloHasFluid=false (got "
                        + upQuads
                        + ")");
    }

    @Test
    void macroLightSamplingSkipsOpaqueSpokeOnPartiallyFilledNeighborAndKeepsDarkCaveZero() {
        BlockStateDescriptorTable table = descriptorTable();
        byte[] lit = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(lit, (byte) 0xF0);
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];

        // LOD 2 (cellDim=4): fill cell (1,1,1) [x=4..7, y=4..7, z=4..7] solid with STONE.
        for (int y = 4; y < 8; y++) {
            for (int z = 4; z < 8; z++) {
                for (int x = 4; x < 8; x++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
        }
        // Place opaque STONE blocks at the exact midpoint sample coords of both UP (6, 8, 6) and
        // SOUTH (6, 6, 8)
        // inside < 25% filled neighbor macro cells, mimicking Minecraft's zero internal
        // packedLight.
        states[VoxelSectionSnapshot.index(6, 8, 6)] = STONE;
        lit[VoxelSectionSnapshot.index(6, 8, 6)] = 0;
        states[VoxelSectionSnapshot.index(6, 6, 8)] = STONE;
        lit[VoxelSectionSnapshot.index(6, 6, 8)] = 0;
        states[VoxelSectionSnapshot.index(6, 7, 8)] = STONE;
        lit[VoxelSectionSnapshot.index(6, 7, 8)] = 0;

        // Enclosed dark cave pocket at cell (1,1,3) facing WEST into (1,1,2): keep cave air at
        // 0x00.
        for (int y = 4; y < 8; y++) {
            for (int z = 12; z < 16; z++) {
                for (int x = 4; x < 8; x++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
        }
        for (int y = 4; y < 8; y++) {
            for (int z = 8; z < 12; z++) {
                for (int x = 4; x < 8; x++) {
                    if (x == 6 && (z == 8 || z == 9)) continue;
                    lit[VoxelSectionSnapshot.index(x, y, z)] = 0;
                }
            }
        }
        for (int y = 4; y < 8; y++) {
            for (int z = 8; z < 12; z++) {
                for (int x = 4; x < 8; x++) {
                    if (!(z == 8 && (y == 6 || y == 7) && x == 6)) {
                        lit[VoxelSectionSnapshot.index(x, y, z)] =
                                (z >= 10) ? (byte) 0 : (byte) 0xF0;
                    }
                }
            }
        }

        VoxelSectionSnapshot snap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        states,
                        lit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection sec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(snap, 2, table, 0xFF45B040);

        boolean checkedUp = false;
        boolean checkedSouth = false;
        boolean checkedNorthCave = false;
        for (int i = 0; i < sec.quadCount(); i++) {
            int w0 = sec.packedVoxelQuads()[i * 2];
            QuadData q = QuadData.unpack(w0, sec.packedVoxelQuads()[i * 2 + 1]);
            int sky = QuadData.unpackMacroSky4(w0);
            if (q.direction() == QuadDirection.UP && q.x() == 1 && q.y() == 1 && q.z() == 1) {
                assertEquals(
                        15,
                        sky,
                        "Sunlit LOD 2 UP face must not black out when midpoint voxel is opaque");
                checkedUp = true;
            } else if (q.direction() == QuadDirection.SOUTH
                    && q.x() == 1
                    && q.y() == 1
                    && q.z() == 1) {
                assertTrue(
                        sky >= 12,
                        "Sunlit LOD 2 SOUTH face must sample open air light (got sky=" + sky + ")");
                checkedSouth = true;
            } else if (q.direction() == QuadDirection.NORTH
                    && q.x() == 1
                    && q.y() == 1
                    && q.z() == 3) {
                assertEquals(0, sky, "Enclosed cave air with 0 sky light must remain sky=0");
                checkedNorthCave = true;
            }
        }
        assertTrue(
                checkedUp && checkedSouth && checkedNorthCave,
                "Expected UP, SOUTH, and NORTH cave quads");
    }

    @Test
    void twoCellStepFillAndAntiCurtainSkirtPredicateObeyZeroCurtainsZeroOverlapZeroCracks() {
        BlockStateDescriptorTable table = descriptorTable();
        byte[] skyLit = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(skyLit, (byte) 0xF0);

        // 1. Floating 1-cell thin shelf at my=2 (y=8..11 at LOD 2 -> x=12..15, y=8..11) with AIR
        // below (y=0..7)
        // AND AIR in halo y=-1: must emit 0 floating curtains below v=2!
        int[] floatingShelf = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = 8; y < 12; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 12; x < 16; x++) {
                    floatingShelf[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
        }
        VoxelSectionSnapshot shelfSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        true,
                        0x3F,
                        true,
                        floatingShelf,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[] {0, 0, 0, 0, 0, 0});
        MacroVoxelDownsampler.DownsampledSection shelfSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(shelfSnap, 2, table, 0xFF45B040);
        for (int i = 0; i < shelfSec.quadCount(); i++) {
            QuadData q =
                    QuadData.unpack(
                            shelfSec.packedVoxelQuads()[i * 2],
                            shelfSec.packedVoxelQuads()[i * 2 + 1]);
            if (q.direction() == QuadDirection.EAST) {
                assertTrue(
                        q.y() >= 2,
                        "Floating sky shelf must NEVER drop hanging curtain into empty air (saw y="
                                + q.y()
                                + ")");
            }
        }

        // 2. Stepped 2-cell cliff drop on +X border (my=2 at x=12..15, interior solid cliff rock
        // x=8..11 at y=0..11,
        // my=0..1 at x=12..15 empty air): v=2 step fill must cover BOTH v-1 (my=1) and v-2 (my=0)
        // without cracks!
        int[] steppedCliff = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int y = 0; y < 12; y++) {
                for (int x = 8; x < 12; x++) {
                    steppedCliff[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
            for (int y = 8; y < 12; y++) {
                for (int x = 12; x < 16; x++) {
                    steppedCliff[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
        }
        VoxelSectionSnapshot stepSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        steppedCliff,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[] {0, 0, 0, 0xFF, 0, 0});
        MacroVoxelDownsampler.DownsampledSection stepSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(stepSnap, 2, table, 0xFF45B040);
        boolean sawMy1 = false;
        boolean sawMy0 = false;
        for (int i = 0; i < stepSec.quadCount(); i++) {
            QuadData q =
                    QuadData.unpack(
                            stepSec.packedVoxelQuads()[i * 2],
                            stepSec.packedVoxelQuads()[i * 2 + 1]);
            if (q.direction() == QuadDirection.EAST && q.x() == 3) {
                if (q.y() <= 1 && q.y() + q.height() > 1) sawMy1 = true;
                if (q.y() == 0) sawMy0 = true;
            }
        }
        assertTrue(
                sawMy1 && sawMy0,
                "v>0 2-cell step fill must seal BOTH v-1 and v-2 below exposed rim");

        // 3. v=0 floor skirt with opaque solid v=1 above (topExposed == false) AND solid y=-1 halo
        // support beneath
        // partial DOWN octant must still emit KEY_FLOOR_SKIRT_DOWN (0 cracks), while floating y=-1
        // air drops 0 skirts!
        int[] floorWithRoof = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 12; x < 16; x++) {
                floorWithRoof[VoxelSectionSnapshot.index(x, -1, z)] = STONE;
                for (int y = 0; y < 8; y++) {
                    floorWithRoof[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
        }
        VoxelSectionSnapshot floorSupportSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        floorWithRoof,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[] {0, 0, 0, 0, 0, 0});
        MacroVoxelDownsampler.DownsampledSection floorSupportSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        floorSupportSnap, 2, table, 0xFF45B040);
        boolean sawV0Skirt = false;
        for (int i = 0; i < floorSupportSec.quadCount(); i++) {
            int w0 = floorSupportSec.packedVoxelQuads()[i * 2];
            int w1 = floorSupportSec.packedVoxelQuads()[i * 2 + 1];
            QuadData q = QuadData.unpack(w0, w1);
            if (q.direction() == QuadDirection.EAST
                    && q.y() == 0
                    && (w1 & QuadData.FLAG_FLOOR_SKIRT_DOWN) != 0) {
                sawV0Skirt = true;
            }
        }
        assertTrue(
                sawV0Skirt,
                "v=0 floor with solid v=1 above and non-opaque halo support below must still emit floor skirt");

        // Floating island floor at y=0 (halo y=-1 == AIR, DOWN resident=true, partial=0) -> 0 floor
        // skirt curtains!
        int[] floatingIsland = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 12; x < 16; x++) {
                for (int y = 0; y < 4; y++) {
                    floatingIsland[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
        }
        VoxelSectionSnapshot islandSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        floatingIsland,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[] {0, 0, 0, 0, 0, 0});
        MacroVoxelDownsampler.DownsampledSection islandSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(islandSnap, 2, table, 0xFF45B040);
        for (int i = 0; i < islandSec.quadCount(); i++) {
            int w1 = islandSec.packedVoxelQuads()[i * 2 + 1];
            assertEquals(
                    0,
                    w1 & QuadData.FLAG_FLOOR_SKIRT_DOWN,
                    "Floating island above empty air with resident DOWN section must emit 0 downward skirt curtains");
        }
    }

    @Test
    void partialSubVoxelTopDropExposesVerticalSideFaceToPreventWatertightCracks() {
        BlockStateDescriptorTable table = descriptorTable();
        byte[] skyLit = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(skyLit, (byte) 0xF0);
        int[] blocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                // West column (x < 8): full 16m ceiling height (y=0..15) so topDrop4=0;
                // East neighbor (x >= 8, z < 8): 1m lower/sloped (y=0..14 -> fine1m drop=0, or 2m
                // y=15 missing/slab).
                int maxY = (x == 8 && z == 4) ? 14 : 15;
                for (int y = 0; y <= maxY; y++) {
                    blocks[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
        }
        VoxelSectionSnapshot snap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        blocks,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[] {0, 0, 0, 0, 0, 0});
        // Fine1m (cellDim=1): self at (7, 15, 4) has topDrop4=0, neighbor at (8, 14, 4) is air at
        // y=15;
        // also check direct MacroSectionMesher with topDrop4=4 (< 8) on neighbor (nbDrop == 0 at
        // cellDim=2)!
        MacroCellAggregator.MacroCellGridSoa grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        1,
                        table,
                        0xFF45B040,
                        0xFF2D8A2E,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        int leftIdx = grid.index(3, 7, 2);
        int rightIdx = grid.index(4, 7, 2);
        int leftFlag = (MacroCellAggregator.FLAG_SOLID | MacroCellAggregator.FLAG_TERRAIN_SOLID);
        grid.setCellMetrics(
                leftIdx,
                leftFlag,
                0xFFFFFFFF,
                0xFFFFFFFF,
                0xFFFFFFFF,
                3,
                0,
                0,
                0,
                1.0f,
                0f,
                0f,
                0f,
                1f,
                1f,
                1f,
                1f,
                0f);
        // Set fractional nbDrop4 = 4 (< 8!) on rightIdx while remaining solid: side face MUST NOT
        // be culled!
        grid.setCellMetrics(
                rightIdx,
                leftFlag,
                0xFFFFFFFF,
                0xFFFFFFFF,
                0xFFFFFFFF,
                3,
                0,
                4,
                0,
                1.0f,
                0f,
                0f,
                0f,
                1f,
                1f,
                1f,
                1f,
                0f);
        MacroVoxelDownsampler.DownsampledSection meshed =
                MacroSectionMesher.emitMacroSectionSoa(1, grid, null, table, null);
        boolean sawEastFaceAtStep = false;
        for (int i = 0; i < meshed.quadCount(); i++) {
            QuadData q =
                    QuadData.unpack(
                            meshed.packedVoxelQuads()[i * 2], meshed.packedVoxelQuads()[i * 2 + 1]);
            if (q.direction() == QuadDirection.EAST && q.x() == 3 && q.y() == 7 && q.z() == 2) {
                sawEastFaceAtStep = true;
            }
        }
        assertTrue(
                sawEastFaceAtStep,
                "Fractional nbDrop4=4 (< 8) neighbor step must expose taller cell's side face to stay watertight");
    }

    private static boolean hasQuadInDirection(
            MacroVoxelDownsampler.DownsampledSection sec, QuadDirection dir) {
        for (int i = 0; i < sec.quadCount(); i++) {
            QuadData q =
                    QuadData.unpack(
                            sec.packedVoxelQuads()[i * 2], sec.packedVoxelQuads()[i * 2 + 1]);
            if (q.direction() == dir) {
                return true;
            }
        }
        return false;
    }
}
